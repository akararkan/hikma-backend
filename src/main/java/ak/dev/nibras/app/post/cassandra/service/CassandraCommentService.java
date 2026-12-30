package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.realtime.PostRealtimeEvent;
import ak.dev.nibras.app.post.realtime.PostRealtimeEventType;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.common.cache.DedupGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Cassandra-backed comments + replies.
 *
 * Depth-1 rule (project convention): a "reply to a reply" lands as a SIBLING
 * of the existing reply, NOT a deeper child. Implemented by resolving the
 * target's true parent through {@code comment_lookup} before writing the row.
 *
 * Write fan-out per top-level comment:
 *   • comments_by_post     ← chronological per-post thread
 *   • comment_lookup       ← point-read metadata (post_id, created_at, ...)
 *   • post_counters++      ← post's comment_count
 *   (no counter row needed for the comment itself yet — created on first react)
 *
 * Write fan-out per reply:
 *   • replies_by_comment   ← thread under the top-level comment
 *   • comment_lookup       ← parent_id pointing at the resolved top-level
 *   • comment_counters++   ← parent's reply_count
 *   • post_counters++      ← yes, the post's comment_count too (replies count)
 *
 * Edit / delete need the original (post_id|parent_id, created_at) — we fetch
 * that from comment_lookup, which is keyed by comment_id alone.
 *
 * Hard delete: the comment / reply row is physically removed from
 * {@code comments_by_post} (or {@code replies_by_comment}), plus its
 * lookup-table row. Deleting a top-level comment also range-deletes its
 * entire reply partition in one tombstone — keeps the parent partition
 * scan-cheap and prevents orphan replies. Counters decrement to match.
 * The previous "soft delete" pattern (UPDATE is_deleted=true) left rows
 * in place forever and bloated long threads; that's gone now.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CassandraCommentService {

    private final CommentByPostRepository   commentRepo;
    private final ReplyByCommentRepository  replyRepo;
    private final CommentLookupRepository   lookupRepo;
    private final CommentCounterRepository  commentCounterRepo;
    private final CounterService            counterService;
    private final PostRealtimePublisher     realtimePublisher;
    private final PostByIdRepository        postRepo;
    private final UserRepository            userRepo;
    private final CassandraNotificationService notificationService;
    private final DedupGuard                   dedupGuard;
    private final ak.dev.nibras.app.common.service.MentionService mentionService;
    private final AuthorAffinityService        affinityService;
    /**
     * Automated text moderation (docs/moderation/). Replaces the direct
     * {@code PlatformKeywordService} calls that used to sit at the top of
     * create/reply — the deny-list still runs, inside the gateway, followed by
     * the model, and the edit path is now covered too.
     */
    private final ContentModerationService     contentModeration;
    /** Feed v2: a visible comment becomes social context; a removed one retracts it. */
    private final FeedSignals                  feedSignals;
    /** Create flow: the creator's "turn comments off" choice (docs/create/CREATE_FLOW.md section 6.1). Absent in unit tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.create.postsettings.PostSettingsService postSettings;

    /**
     * Your activity (docs/activity-manage/): "my comments" index, written with every comment and reply and removed with every delete.
     * Optional like {@code postSettings}: absent in unit tests. A failed write never fails the comment; the backfill repairs it.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository byAuthorRepo;

    private void indexAuthor(UUID authorId, Instant createdAt, UUID commentId, UUID postId, UUID parentId, boolean reply) {
        if (byAuthorRepo == null || authorId == null) return;
        try {
            byAuthorRepo.put(ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorEntity.builder()
                    .authorId(authorId).createdAt(createdAt).commentId(commentId)
                    .postId(postId).parentId(parentId).reply(reply).build());
        } catch (RuntimeException e) {
            log.warn("[COMMENT] my-comments index not written ({})", e.getClass().getSimpleName());
        }
    }

    private void unindexAuthor(UUID authorId, Instant createdAt, UUID commentId) {
        if (byAuthorRepo == null || authorId == null || createdAt == null) return;
        try {
            byAuthorRepo.deleteRow(authorId, createdAt, commentId);
        } catch (RuntimeException e) {
            log.warn("[COMMENT] my-comments index row not removed ({})", e.getClass().getSimpleName());
        }
    }

    /** Comments turned off by the creator: new comments and replies are refused; existing ones stay readable. */
    private void requireCommentsOn(UUID postId) {
        if (postSettings == null) return;
        boolean off;
        try { off = postSettings.commentsOff(postId); }
        catch (RuntimeException e) { log.debug("[COMMENT] settings lookup skipped for {}: {}", postId, e.getMessage()); return; }
        if (off) {
            throw new ak.dev.nibras.app.common.exception.AppException("Comments are turned off for this post.",
                    org.springframework.http.HttpStatus.FORBIDDEN, "COMMENTS_DISABLED");
        }
    }

    // ── Create top-level comment ─────────────────────────────────────────────

    public CommentByPostEntity createComment(UUID postId, UUID authorId,
                                             String text, String mediaUrl, String mediaType) {
        requireCommentsOn(postId);
        // Dedup BEFORE moderation: a client retry must not open a second
        // moderation case for text that already has a verdict, and returning the
        // stored row is the whole point of the guard.
        if (dedupGuard.isDuplicate("post-comment", postId, authorId, text)) {
            log.debug("[COMMENT] dedup hit — author={} post={} skipping duplicate", authorId, postId);
            CommentByPostEntity existing = mostRecentMatchingComment(postId, authorId, text);
            if (existing != null) return existing;
        }

        UUID    commentId = UUID.randomUUID();
        Instant now       = Instant.now();

        // Automated moderation (docs/moderation/) — throws CONTENT_REJECTED
        // before any row exists when the verdict blocks.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, commentId.toString(), authorId)
                        .parent(postId.toString())
                        .field("body", text));

        CommentByPostEntity row = CommentByPostEntity.builder()
                .postId(postId).createdAt(now).commentId(commentId)
                .authorId(authorId).textContent(text)
                .mediaUrl(mediaUrl).mediaType(mediaType)
                .deleted(false).edited(false)
                .moderationStatus(heldMarker(moderation))
                .limited(limitedFlag(moderation))
                .build();
        commentRepo.save(row);

        lookupRepo.save(CommentLookupEntity.builder()
                .commentId(commentId).postId(postId).parentId(null)
                .authorId(authorId).createdAt(now).reply(false)
                .moderationStatus(heldMarker(moderation))
                .limited(limitedFlag(moderation))
                .build());
        indexAuthor(authorId, now, commentId, postId, null, false);

        // The counter is bumped even while held. It is a thread-size hint the
        // author can already see on their own comment, and leaving it until
        // approval would make the count jump around as held comments clear —
        // worse than being off by one for a few seconds. The applier does not
        // re-bump it.
        counterService.incrementPostComments(postId);
        affinityService.recordForPost(authorId, postId, AuthorAffinityService.WEIGHT_COMMENT);

        // Broadcast and @mention pings push the raw body to other users
        // regardless of any read-path filter, so they wait for a verdict.
        if (moderation.held()) {
            log.debug("[COMMENT] {} held for moderation ({})", commentId, moderation.status());
            return row;
        }
        publishComment(postId, commentId, null, authorId, text, mediaUrl, mediaType, null, moderation.limited());
        return row;
    }

    /**
     * The outward-facing half of a comment create: realtime broadcast, author
     * notification, @mention scan.
     *
     * <p>Split out so {@code PostCommentModerationApplier} runs the identical
     * steps when a held comment is approved later.</p>
     */
    public void publishComment(UUID postId, UUID commentId, UUID parentId, UUID authorId,
                               String text, String mediaUrl, String mediaType) {
        publishComment(postId, commentId, parentId, authorId, text, mediaUrl, mediaType, null);
    }

    /**
     * {@code replyToUserId}: the author of the comment the user tapped Reply on. A reply to a reply is stored under
     * the thread's first comment (depth 1), so without this the person actually answered was never told. Null on
     * the moderation-release path, which does not keep it; the thread's first author is still told there, and the
     * "@name" the app puts at the start of the reply reaches the person answered as a mention.
     */
    public void publishComment(UUID postId, UUID commentId, UUID parentId, UUID authorId,
                               String text, String mediaUrl, String mediaType, UUID replyToUserId) {
        publishComment(postId, commentId, parentId, authorId, text, mediaUrl, mediaType, replyToUserId, false);
    }

    /**
     * {@code limited}: text moderation v2 limited the text. It is delivered as usual, but the notification and push carry generic wording (never the
     * text) and the realtime event is marked so a live client folds it.
     */
    public void publishComment(UUID postId, UUID commentId, UUID parentId, UUID authorId,
                               String text, String mediaUrl, String mediaType, UUID replyToUserId, boolean limited) {
        Set<UUID> notified = Set.of();
        if (parentId == null) {
            broadcast(postId, commentId, null, authorId, text, mediaUrl, mediaType,
                      PostRealtimeEventType.COMMENT_CREATED, limited);
            notifyPostCommented(postId, commentId, authorId, limited ? null : text);
        } else {
            broadcast(postId, commentId, parentId, authorId, text, mediaUrl, null,
                      PostRealtimeEventType.REPLY_CREATED, limited);
            notified = replyRecipients(parentId, authorId, replyToUserId);
            for (UUID recipient : notified) notifyReply(recipient, parentId, commentId, authorId, limited ? null : text);
        }
        scanMentions(text, commentId, postId, authorId, notified);
        // Held comments never reach here until a moderator clears them — so a comment that is still
        // pending can never become a friend's "commented on this" story.
        feedSignals.commented(authorId, postId, commentId, parentId != null);
    }

    /**
     * {@code null} once a comment is cleared — the column doubles as the read
     * gate, and a null there is the "predates moderation / approved" case every
     * other status column in this package already uses.
     */
    private static String heldMarker(ModerationOutcome moderation) {
        return moderation.held() ? moderation.status().name() : null;
    }

    /** Text moderation v2: TRUE when the text was limited, else null (a null cell is not written, and an old row reads the same). */
    private static Boolean limitedFlag(ModerationOutcome moderation) {
        return moderation.limited() ? Boolean.TRUE : null;
    }

    // ── Create reply (flat-at-1 enforcement) ────────────────────────────────

    public ReplyByCommentEntity replyTo(UUID targetCommentId, UUID authorId,
                                        String text, String mediaUrl) {
        CommentLookupEntity target = requireLookup(targetCommentId);

        requireCommentsOn(target.getPostId());
        requireLivePost(target.getPostId());

        if (dedupGuard.isDuplicate("post-reply", targetCommentId, authorId, text)) {
            log.debug("[REPLY] dedup hit — author={} target={} skipping duplicate", authorId, targetCommentId);
            ReplyByCommentEntity existing = mostRecentMatchingReply(
                    Boolean.TRUE.equals(target.getReply()) ? target.getParentId() : targetCommentId,
                    authorId, text);
            if (existing != null) return existing;
        }

        // Resolve the *true* parent. If target itself is a reply, attach to
        // its parent (so we stay at depth 1). If it's a top-level comment,
        // attach to it directly.
        UUID truParentId = Boolean.TRUE.equals(target.getReply())
                ? target.getParentId()
                : targetCommentId;

        UUID    postId   = target.getPostId();
        UUID    replyId  = UUID.randomUUID();
        Instant now      = Instant.now();

        // The keyword hit this replaces was recorded against targetCommentId —
        // the PARENT — so the queue row pointed at the wrong content. The case
        // is keyed on the new reply's own id.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, replyId.toString(), authorId)
                        .parent(truParentId.toString())
                        .asReply()
                        .field("body", text));

        ReplyByCommentEntity row = ReplyByCommentEntity.builder()
                .parentId(truParentId).createdAt(now).replyId(replyId)
                .authorId(authorId).postId(postId).textContent(text)
                .mediaUrl(mediaUrl).deleted(false).edited(false)
                .moderationStatus(heldMarker(moderation))
                .limited(limitedFlag(moderation))
                .build();
        replyRepo.save(row);

        lookupRepo.save(CommentLookupEntity.builder()
                .commentId(replyId).postId(postId).parentId(truParentId)
                .authorId(authorId).createdAt(now).reply(true)
                .moderationStatus(heldMarker(moderation))
                .limited(limitedFlag(moderation))
                .build());
        indexAuthor(authorId, now, replyId, postId, truParentId, true);

        counterService.incrementCommentReplies(truParentId);
        counterService.incrementPostComments(postId);
        affinityService.recordForPost(authorId, postId, AuthorAffinityService.WEIGHT_COMMENT);

        if (moderation.held()) {
            log.debug("[REPLY] {} held for moderation ({})", replyId, moderation.status());
            return row;
        }
        publishComment(postId, replyId, truParentId, authorId, text, mediaUrl, null, target.getAuthorId());
        return row;
    }

    // ── Edit ─────────────────────────────────────────────────────────────────

    /**
     * Author-only edit. Re-enters moderation (§5.5) using the roadmap's
     * "lightweight" option for comments: the new text is checked synchronously
     * and a rejection refuses the edit outright, leaving the original body in
     * place, rather than taking down a comment that was fine until the author
     * tried to change it.
     */
    public void editComment(UUID commentId, UUID authorId, String newText) {
        CommentLookupEntity meta = requireLookup(commentId);
        if (!meta.getAuthorId().equals(authorId)) {
            throw new SecurityException(PostMessages.NOT_AUTHOR_MSG);
        }
        // An edit carries text only (no media), so blank text would wipe the comment.
        if (newText == null || newText.isBlank()) {
            throw new BadRequestException(PostMessages.COMMENT_EMPTY_MSG, PostMessages.COMMENT_EMPTY);
        }
        if (newText.length() > MAX_EDIT_LENGTH) {
            throw new BadRequestException(PostMessages.COMMENT_TOO_LONG_MSG.formatted(MAX_EDIT_LENGTH),
                    PostMessages.COMMENT_TOO_LONG);
        }
        requireMutableThread(meta.getPostId());

        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.POST_COMMENT, commentId.toString(), authorId)
                        .parent(meta.getPostId() == null ? null : meta.getPostId().toString())
                        .field("body", newText));

        // Pre-edit text so the mention scan only pings NEWLY added handles.
        String oldText;
        String marker = heldMarker(moderation);
        java.time.Instant editedAt = java.time.Instant.now();
        if (Boolean.TRUE.equals(meta.getReply())) {
            oldText = replyRepo.findRow(meta.getParentId(), meta.getCreatedAt(), commentId)
                    .map(ReplyByCommentEntity::getTextContent).orElse(null);
            replyRepo.editText(meta.getParentId(), meta.getCreatedAt(), commentId, newText);
            replyRepo.setEditedAt(meta.getParentId(), meta.getCreatedAt(), commentId, editedAt);
            replyRepo.setModerationStatus(meta.getParentId(), meta.getCreatedAt(), commentId, marker);
            replyRepo.setLimited(meta.getParentId(), meta.getCreatedAt(), commentId, limitedFlag(moderation));
        } else {
            oldText = commentRepo.findRow(meta.getPostId(), meta.getCreatedAt(), commentId)
                    .map(CommentByPostEntity::getTextContent).orElse(null);
            commentRepo.editText(meta.getPostId(), meta.getCreatedAt(), commentId, newText);
            commentRepo.setEditedAt(meta.getPostId(), meta.getCreatedAt(), commentId, editedAt);
            commentRepo.setModerationStatus(meta.getPostId(), meta.getCreatedAt(), commentId, marker);
            commentRepo.setLimited(meta.getPostId(), meta.getCreatedAt(), commentId, limitedFlag(moderation));
        }
        meta.setModerationStatus(marker);
        meta.setLimited(limitedFlag(moderation));
        meta.setEditedAt(editedAt);
        lookupRepo.save(meta);

        if (moderation.held()) {
            log.debug("[COMMENT] edit of {} held for moderation ({})", commentId, moderation.status());
            return;
        }
        broadcast(meta.getPostId(), commentId, meta.getParentId(), authorId, newText, null, null,
                  PostRealtimeEventType.COMMENT_EDITED, moderation.limited());
        scanMentions(oldText, newText, commentId, meta.getPostId(), authorId);
    }

    /**
     * @-mention scan for comment/reply text. Create passes {@code oldText=null}
     * (full scan); edit passes the pre-edit body so only newly added handles
     * get pinged. {@code @followers} is never honoured on comments. The
     * author-username read is skipped entirely when the text has no {@code @}.
     */
    private void scanMentions(String newText, UUID commentId, UUID postId, UUID authorId, Set<UUID> alreadyNotified) {
        try {
            if (newText == null || newText.indexOf('@') < 0) return;
            String username = userRepo.findById(authorId)
                    .map(ak.dev.nibras.app.user.entity.User::getUsername).orElse(null);
            mentionService.scanAndPublish(newText,
                    ak.dev.nibras.app.rabbitmq.event.user.MentionSource.POST_COMMENT,
                    commentId, postId, authorId, username,
                    /* allowFollowersToken */ false, alreadyNotified);
        } catch (Exception e) {
            log.warn("[COMMENT] mention scan failed for {}: {}", commentId, e.getMessage());
        }
    }

    private void scanMentions(String oldText, String newText, UUID commentId, UUID postId, UUID authorId) {
        try {
            if (newText == null || newText.indexOf('@') < 0) return;
            String username = userRepo.findById(authorId)
                    .map(ak.dev.nibras.app.user.entity.User::getUsername).orElse(null);
            if (oldText == null) {
                mentionService.scanAndPublish(newText,
                        ak.dev.nibras.app.rabbitmq.event.user.MentionSource.POST_COMMENT,
                        commentId, postId, authorId, username,
                        /* allowFollowersToken */ false);
            } else {
                mentionService.scanAndPublishDelta(oldText, newText,
                        ak.dev.nibras.app.rabbitmq.event.user.MentionSource.POST_COMMENT,
                        commentId, postId, authorId, username);
            }
        } catch (Exception e) {
            log.warn("[COMMENT] mention scan failed for {}: {}", commentId, e.getMessage());
        }
    }

    // ── Hard delete ──────────────────────────────────────────────────────────

    /**
     * Physically remove a comment or reply. Replaces the old soft-delete
     * pattern (UPDATE is_deleted=true) which left rows in the partition
     * forever and made long threads slower to read with every delete.
     *
     * <p>Cascade on top-level: range-deletes the reply partition in a single
     * tombstone and decrements the post's comment counter by 1 + replyCount
     * so the visible total stays accurate. Lookup rows for the orphan replies
     * are not chased per-row (scatter-deletes across many partitions); a
     * background sweeper can reap them, and they're harmless until then since
     * the data rows they point to are gone.</p>
     */
    public void deleteComment(UUID commentId, UUID authorId) {
        CommentLookupEntity meta = requireLookup(commentId);
        if (!meta.getAuthorId().equals(authorId)) {
            throw new SecurityException(PostMessages.NOT_AUTHOR_MSG);
        }
        // Under a deleted post the thread is frozen (it comes back whole on a restore); under a post a moderator removed it is
        // evidence: the author cannot delete their comment there.
        requireMutableThread(meta.getPostId());

        if (Boolean.TRUE.equals(meta.getReply())) {
            replyRepo.hardDelete(meta.getParentId(), meta.getCreatedAt(), commentId);
            lookupRepo.deleteById(commentId);
            counterService.decrementCommentReplies(meta.getParentId());
            counterService.decrementPostComments(meta.getPostId());
            unindexAuthor(authorId, meta.getCreatedAt(), commentId);
        } else {
            long replyCount = commentCounterRepo.findByCommentId(commentId)
                    .map(c -> c.getReplyCount() == null ? 0L : c.getReplyCount())
                    .orElse(0L);
            commentRepo.hardDelete(meta.getPostId(), meta.getCreatedAt(), commentId);
            lookupRepo.deleteById(commentId);
            replyRepo.deleteAllUnder(commentId);
            counterService.decrementPostComments(meta.getPostId());
            counterService.decrementPostCommentsBy(meta.getPostId(), replyCount);
            unindexAuthor(authorId, meta.getCreatedAt(), commentId);
        }

        broadcast(meta.getPostId(), commentId, meta.getParentId(), authorId, null, null, null,
                  PostRealtimeEventType.COMMENT_DELETED);
        feedSignals.commentRemoved(commentId);
    }

    // ── Reads ────────────────────────────────────────────────────────────────

    public List<CommentByPostEntity> commentsForPost(UUID postId, int pageSize) {
        return commentRepo.firstPage(postId, pageSize);
    }

    public List<CommentByPostEntity> commentsForPostAfter(UUID postId, Instant cursor, int pageSize) {
        return commentRepo.nextPage(postId, cursor, pageSize);
    }

    public List<ReplyByCommentEntity> repliesFor(UUID parentCommentId, int pageSize) {
        return replyRepo.firstPage(parentCommentId, pageSize);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** The app's edit sheet allows 5000 characters — the same cap research comments enforce. */
    static final int MAX_EDIT_LENGTH = 5000;

    /** The post a comment or reply belongs to, or null when the comment is unknown. One point read. */
    public UUID postIdOf(UUID commentId) {
        if (commentId == null) return null;
        return lookupRepo.findById(commentId).map(CommentLookupEntity::getPostId).orElse(null);
    }

    /** 404 (not 400) for a comment or reply that does not exist. */
    private CommentLookupEntity requireLookup(UUID commentId) {
        return lookupRepo.findById(commentId)
                .orElseThrow(() -> new ResourceNotFoundException(PostMessages.COMMENT_NOT_FOUND_MSG.formatted(commentId)));
    }

    /**
     * Edit / delete of a comment or reply: 404 when its post is gone or soft-deleted (the thread is frozen and comes back on a
     * restore), and refused (403 POST_LOCKED_BY_MODERATION) while a moderator removed or holds the post (evidence stays).
     */
    private void requireMutableThread(UUID postId) {
        if (postId == null) return;
        PostByIdEntity post = postRepo.findById(postId).orElse(null);
        if (post == null || CassandraPostService.DELETED.equals(post.getStatus())) {
            throw new ResourceNotFoundException("Post", "id", postId);
        }
        if ("REMOVED".equalsIgnoreCase(post.getStatus())) {
            ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(post.getStatus());
        }
    }

    /** 404 when the comment's post is gone or soft-deleted: its thread takes no more writes. One point read. */
    private void requireLivePost(UUID postId) {
        if (postId == null) return;
        PostByIdEntity post = postRepo.findById(postId).orElse(null);
        if (post == null || CassandraPostService.DELETED.equals(post.getStatus())) {
            throw new ResourceNotFoundException("Post", "id", postId);
        }
    }

    // Both dedup helpers scan the NEWEST rows — the duplicate we're trying to
    // return was created moments ago, so it is at the tail of the partition.
    // firstPage() would return the ten OLDEST rows and never find it on any
    // thread with more than ten comments, falling through to create a real
    // duplicate and double-bump the counter.

    private CommentByPostEntity mostRecentMatchingComment(UUID postId, UUID authorId, String text) {
        return commentRepo.newestPage(postId, 10).stream()
                .filter(r -> authorId.equals(r.getAuthorId()))
                .filter(r -> text == null ? r.getTextContent() == null : text.equals(r.getTextContent()))
                .findFirst()
                .orElse(null);
    }

    private ReplyByCommentEntity mostRecentMatchingReply(UUID parentId, UUID authorId, String text) {
        return replyRepo.newestPage(parentId, 10).stream()
                .filter(r -> authorId.equals(r.getAuthorId()))
                .filter(r -> text == null ? r.getTextContent() == null : text.equals(r.getTextContent()))
                .findFirst()
                .orElse(null);
    }

    // ── Notification fan-out (async; enrichment runs on the executor) ─────
    // The post / user / comment-lookup reads needed to populate the
    // notification body happen INSIDE the deliverAsync(Supplier) lambda so
    // they execute on the background thread, not the request thread.

    private void notifyPostCommented(UUID postId, UUID commentId, UUID actorId, String text) {
        boolean generic = text == null;           // limited by text moderation v2: the wording never carries the text
        String previewSnap = generic ? "" : preview(text);
        notificationService.deliverAsync(() -> {
            PostByIdEntity post = postRepo.findById(postId).orElse(null);
            if (post == null || post.getAuthorId() == null) return null;
            String actor = actorLabel(actorId);
            return new CassandraNotificationService.DeliverRequest(
                    post.getAuthorId(),
                    NotificationKind.POST_COMMENTED,
                    PostMessages.NOTIF_POST_COMMENTED_TITLE,
                    generic ? PostMessages.NOTIF_POST_COMMENTED_BODY_GENERIC.formatted(actor) : PostMessages.NOTIF_POST_COMMENTED_BODY.formatted(actor, previewSnap),
                    actorId,
                    "Post", postId,
                    "POST_COMMENTED:" + postId
            );
        });
    }

    /**
     * Who hears about a reply, each person once: the author of the comment tapped, then the thread's first author
     * when that is someone else. Never the replier. Ordered, so the person answered comes first.
     */
    Set<UUID> replyRecipients(UUID rootCommentId, UUID actorId, UUID replyToUserId) {
        Set<UUID> out = new java.util.LinkedHashSet<>();
        if (replyToUserId != null) out.add(replyToUserId);
        UUID rootAuthor = lookupRepo.findById(rootCommentId).map(CommentLookupEntity::getAuthorId).orElse(null);
        if (rootAuthor != null) out.add(rootAuthor);
        out.remove(actorId);
        return out;
    }

    private void notifyReply(UUID recipientId, UUID parentCommentId, UUID replyId,
                             UUID actorId, String text) {
        boolean generic = text == null;           // limited by text moderation v2: the wording never carries the text
        String previewSnap = generic ? "" : preview(text);
        notificationService.deliverAsync(() -> {
            String actor = actorLabel(actorId);
            return new CassandraNotificationService.DeliverRequest(
                    recipientId,
                    NotificationKind.POST_COMMENT_REPLIED,
                    PostMessages.NOTIF_POST_COMMENT_REPLIED_TITLE,
                    generic ? PostMessages.NOTIF_POST_COMMENT_REPLIED_BODY_GENERIC.formatted(actor) : PostMessages.NOTIF_POST_COMMENT_REPLIED_BODY.formatted(actor, previewSnap),
                    actorId,
                    "Comment", replyId,
                    "POST_COMMENT_REPLIED:" + parentCommentId
            );
        });
    }

    private String actorLabel(UUID actorId) {
        if (actorId == null) return "Someone";
        return userRepo.findById(actorId)
                .map(User::getUsername)
                .map(u -> "@" + u)
                .orElse("Someone");
    }

    private static String preview(String text) {
        if (text == null) return "";
        String trimmed = text.length() > 80 ? text.substring(0, 80) + "…" : text;
        return trimmed.replace("\n", " ");
    }

    // Counter columns are eventually consistent — re-reading right after an
    // increment can return a stale value, so we don't bundle fresh counts in
    // realtime events. Clients apply the +1 / -1 delta locally from the event
    // type and reconcile via REST on the next fetch.
    private void broadcast(UUID postId, UUID commentId, UUID parentId, UUID actorId,
                           String text, String mediaUrl, String mediaType,
                           PostRealtimeEventType type) {
        broadcast(postId, commentId, parentId, actorId, text, mediaUrl, mediaType, type, false);
    }

    private void broadcast(UUID postId, UUID commentId, UUID parentId, UUID actorId,
                           String text, String mediaUrl, String mediaType,
                           PostRealtimeEventType type, boolean limited) {
        try {
            realtimePublisher.publish(postId, PostRealtimeEvent.builder()
                    .eventType(type)
                    .postId(postId)
                    .commentId(commentId)
                    .parentCommentId(parentId)
                    .actorId(actorId)
                    .textContent(text)
                    .mediaUrl(mediaUrl)
                    .mediaType(mediaType)
                    .limited(limited ? Boolean.TRUE : null)
                    .build());
        } catch (Exception e) {
            log.debug("[COMMENT] realtime broadcast skipped: {}", e.getMessage());
        }
    }
}
