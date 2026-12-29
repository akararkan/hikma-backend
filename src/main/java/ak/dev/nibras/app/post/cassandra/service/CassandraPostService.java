package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentReactionRepository;
import ak.dev.nibras.app.post.cassandra.repository.MediaByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveByUserRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.ShareByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.ViewByPostRepository;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import ak.dev.nibras.app.user.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Cassandra-backed post write path. The hot insert path is:
 *
 *   0.  Automated text moderation ← NEW: quarantine-then-publish (§5)
 *   1.  posts_by_id              ← canonical
 *   2.  posts_by_author          ← profile feed
 *   3.  reels_by_day (REEL only) ← global reels discover feed
 *   4.  Trigger asynchronous fanout to feed_by_user for every follower
 *   5.  Index in Elasticsearch (best effort; not in the critical path)
 *
 * Steps 1-3 are synchronous so the create endpoint can return a complete
 * post. Steps 4 & 5 are async so a creator with 1M followers isn't blocked.
 *
 * <p>Step 0 runs BEFORE anything is written. The moderation case stores its own
 * copy of the text, so a rejection can be recorded and explained without ever
 * persisting the post — which is why a blocked post leaves no row behind, the
 * same contract the keyword blocklist already had here.</p>
 *
 * <p>When the verdict is APPROVED (the overwhelming majority, decided inline in
 * well under a second) steps 1-8 run exactly as they always did. When it is
 * held, the row is written with {@code status = PENDING_REVIEW} — which
 * {@code PostHydrator.isServable} and the single-post read already hide — and
 * every <em>publication</em> side effect is skipped. Fan-out is the important
 * one: it copies a text preview into up to 50k follower rows and fires a
 * notification each, and none of that is undoable, so it must not happen for
 * content that has not cleared. {@code PostModerationApplier} runs those steps
 * later if and when the case is approved.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CassandraPostService {

    /** Guest mode: tells the CDN and the guest projection that this changed (fire-and-forget, never throws). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher guestPurge;


    private final PostTopicIndex postTopicIndex;
    private final ak.dev.nibras.app.knowledge.topics.TopicLinks topicLinks;
    private final PostByIdRepository       postByIdRepo;
    private final PostByAuthorRepository   postByAuthorRepo;
    /**
     * Automated text moderation (docs/moderation/). Replaces the direct
     * {@code PlatformKeywordService} call that used to live in createPost — the
     * deny-list still runs, but now inside the gateway, followed by the model.
     */
    private final ContentModerationService contentModeration;
    private final ReelsByDayRepository     reelsByDayRepo;
    private final FeedTimelineService      feedTimelineService;
    private final PostSearchService        postSearchService;
    private final CassandraSoundService    soundService;
    /** Reels viewer: the immutable publish time and the sound a reel uses (docs/feed/REELS_VIEWER.md). */
    private final org.springframework.beans.factory.ObjectProvider<ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore> reelMeta;
    private final CassandraHashtagService  hashtagService;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    private final UserActivityService      userActivityService;
    /** Feed v2: reposts become friend-shared stories; a removed post retracts all its social context. */
    private final ak.dev.nibras.app.feed.social.FeedSignals feedSignals;

    // Edit / delete own posts (docs/post-actions/): the one conditional writer, the Recently-deleted index and purge schedule, the purge
    // routine (the old cascade lives there now), audit and realtime.
    private final ak.dev.nibras.app.post.actions.PostLwt postLwt;
    private final ak.dev.nibras.app.post.cassandra.repository.DeletedPostByAuthorRepository deletedIndex;
    private final ak.dev.nibras.app.post.actions.PostPurgeQueue purgeQueue;
    private final ak.dev.nibras.app.post.actions.PostPurgeService purger;
    /** Quarantine workflow: posts wait for their media to be approved (inert unless ENFORCE). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.workflow.PostPublicationGate mediaGate;
    /** Audit rows (field names only), realtime events (no text) and the cover-ownership check: absent in unit tests that do not need them. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.actions.PostActionAudit audit;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.actions.PostLifecycleEvents lifecycleEvents;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.actions.OwnedAssets ownedAssets;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.post.actions.PostCoverRefs coverRefs;
    /** The profile post count is cached for 30 s: a delete or a restore evicts it. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.cache.CacheManager cacheManager;
    /** Days in Recently deleted, and the longest caption an edit accepts (create has no cap; this one stops abuse). */
    @org.springframework.beans.factory.annotation.Value("${app.post-actions.retention-days:30}")
    private int retentionDays = 30;
    @org.springframework.beans.factory.annotation.Value("${app.post-actions.max-text-length:10000}")
    private int maxTextLength = 10_000;

    /**
     * Create a post and persist it across every denormalized table that needs
     * a copy. The returned entity is the canonical posts_by_id row.
     */
    public PostByIdEntity createPost(CreatePostCommand cmd) {
        return createPost(cmd, null);
    }

    /**
     * Same as {@link #createPost(CreatePostCommand)} with an id chosen by the caller, so a retry after a crash is idempotent
     * (Create flow, docs/create/CREATE_FLOW.md 10.6): when a live post with this id already exists, that post is returned
     * (its feed rows are re-written with its own stored time, which are plain upserts) instead of a second one being created.
     * A deleted post's id is never reused: the call then falls back to a fresh id.
     */
    public PostByIdEntity createPost(CreatePostCommand cmd, UUID fixedId) {
        UUID chosen = fixedId;
        if (fixedId != null) {
            PostByIdEntity prior = postByIdRepo.findById(fixedId).orElse(null);
            if (prior != null && !DELETED.equals(prior.getStatus())) {
                log.info("[POST] {} already exists (a retry after an interrupted create): adopted, not created twice", fixedId);
                repairFeedRows(prior);
                return prior;
            }
            if (prior != null) chosen = null;          // a deleted post's id never comes back
        }
        final UUID id = chosen != null ? chosen : UUID.randomUUID();
        // The topic is checked before anything is moderated or written.
        Integer topicId = usableTopic(cmd.topicId());
        Instant now       = Instant.now();
        String  preview   = preview(cmd.textContent());

        // 0. Automated moderation (docs/moderation/) — deny-list, then the model.
        //    Throws CONTENT_REJECTED before any row exists when the verdict blocks;
        //    the blocklist hit / model scores are already recorded by then.
        ModerationOutcome moderation = contentModeration.submitOrThrow(
                ModerationSubmission.of(ModeratedEntityType.POST, id.toString(), cmd.authorId())
                        .field("body", cmd.textContent())
                        .field("location", cmd.locationName())
                        .field("audio_track", cmd.audioTrackName()));

        // Quarantine workflow (ENFORCE): media that is not approved yet keeps the post hidden and unpublished.
        List<UUID> waitingMedia = mediaGate == null ? List.of() : mediaGate.unapproved(cmd.mediaIds());
        boolean mediaHeld = !waitingMedia.isEmpty();

        // For reels, prefer the VIDEO-typed URL so feed rows always point to playable media.
        // For other post types, the first URL (typically the cover image) is correct.
        String  coverMedia = "REEL".equals(cmd.postType())
                              ? firstVideoUrl(cmd.mediaUrls(), cmd.mediaTypes())
                              : (cmd.mediaUrls() == null || cmd.mediaUrls().isEmpty() ? null : cmd.mediaUrls().get(0));

        // 1. canonical record
        PostByIdEntity canonical = PostByIdEntity.builder()
                .id(id)
                .authorId(cmd.authorId())
                .postType(cmd.postType())
                // "PUBLISHED" when moderation cleared it inline, otherwise
                // "PENDING_REVIEW" — already hidden by PostHydrator.isServable,
                // the single-post 404 gate, and GlobalSearchService.DEAD_STATUSES.
                .status(mediaHeld && !moderation.held() ? "PENDING_REVIEW" : moderation.postStatus())
                // text moderation v2: a limited caption is shown as usual but kept out of previews, search and guests (null = not limited)
                .limited(moderation.limited() ? Boolean.TRUE : null)
                .visibility(cmd.visibility())
                .textContent(cmd.textContent())
                .audioTrackUrl(cmd.audioTrackUrl())
                .audioTrackName(cmd.audioTrackName())
                .locationName(cmd.locationName())
                .locationLat(cmd.locationLat())
                .locationLng(cmd.locationLng())
                .sharedPostId(cmd.sharedPostId())
                .shareLink(cmd.shareLink())
                .mediaUrls(cmd.mediaUrls())
                .mediaTypes(cmd.mediaTypes())
                .mediaIds(cmd.mediaIds())
                .thumbnailUrl(cmd.thumbnailUrl())
                .topicId(topicId)
                .createdAt(now)
                .updatedAt(now)
                .build();
        postByIdRepo.save(canonical);
        postTopicIndex.add(canonical);

        // 2. profile feed entry
        postByAuthorRepo.save(PostByAuthorEntity.builder()
                .authorId(cmd.authorId())
                .createdAt(now)
                .postId(id)
                .postType(cmd.postType())
                .visibility(cmd.visibility())
                .textPreview(preview)
                .mediaUrl(coverMedia)
                .build());

        // 3. reel global feed
        if ("REEL".equals(cmd.postType())) {
            reelsByDayRepo.save(ReelsByDayEntity.builder()
                    .dayBucket(LocalDate.now(ZoneOffset.UTC).toString())
                    .createdAt(now)
                    .postId(id)
                    .authorId(cmd.authorId())
                    .textPreview(preview)
                    .mediaUrl(coverMedia)
                    .build());
        }

        // Steps 4-8 are PUBLICATION side effects: they push the text out to
        // followers, search, tag feeds and mention inboxes. None of them is
        // reversible, so a post that has not cleared moderation must not run
        // them — PostModerationApplier.onApproved does exactly this block when
        // the deferred verdict lands.
        // Sound adoption is ownership bookkeeping, not publication — a held post
        // still legitimately uses the sound — so it runs either way. Cheap (two
        // writes) and kept synchronous so trending counts stay accurate.
        if (cmd.soundId() != null) {
            soundService.recordPostUsage(cmd.soundId(), id, cmd.authorId(), now);
            if ("REEL".equals(cmd.postType())) {
                try { reelMeta.ifAvailable(m -> m.recordSound(id, cmd.authorId(), cmd.soundId())); }
                catch (Exception ex) { log.debug("[POST] reel sound not recorded for {}: {}", id, ex.getMessage()); }
            }
        }

        if (mediaHeld) {
            mediaGate.registerWaits(id, waitingMedia);   // re-checks: an asset approved meanwhile publishes at once
        }
        if (moderation.held() || mediaHeld) {
            log.debug("[POST] {} held for moderation ({}) / media {}, publication deferred",
                      id, moderation.status(), mediaHeld ? "pending" : "clear");
            return canonical;
        }

        // a limited caption is stored in no denormalised preview (feed rows, tag pages, profile grid)
        publishSideEffects(canonical, moderation.limited() ? null : preview, coverMedia);
        return canonical;
    }

    /** The per-author and reel rows of a post, as idempotent upserts keyed on the post's own stored time. */
    private void repairFeedRows(PostByIdEntity c) {
        try {
            String preview = Boolean.TRUE.equals(c.getLimited()) ? null : preview(c.getTextContent());
            String coverMedia = "REEL".equals(c.getPostType())
                    ? firstVideoUrl(c.getMediaUrls(), c.getMediaTypes())
                    : (c.getMediaUrls() == null || c.getMediaUrls().isEmpty() ? null : c.getMediaUrls().get(0));
            postTopicIndex.add(c);
            postByAuthorRepo.save(PostByAuthorEntity.builder()
                    .authorId(c.getAuthorId()).createdAt(c.getCreatedAt()).postId(c.getId()).postType(c.getPostType())
                    .visibility(c.getVisibility()).textPreview(preview).mediaUrl(coverMedia).build());
            if ("REEL".equals(c.getPostType())) {
                reelsByDayRepo.save(ReelsByDayEntity.builder()
                        .dayBucket(c.getCreatedAt().atZone(ZoneOffset.UTC).toLocalDate().toString())
                        .createdAt(c.getCreatedAt()).postId(c.getId()).authorId(c.getAuthorId())
                        .textPreview(preview).mediaUrl(coverMedia).build());
            }
        } catch (RuntimeException e) {
            log.warn("[POST] could not re-write the feed rows of adopted post {}: {}", c.getId(), e.getMessage());
        }
    }

    /**
     * Everything that makes a post visible beyond its author: follower fan-out,
     * search indexing, tag/mention extraction, activity feed.
     *
     * <p>Extracted so {@code PostModerationApplier} can run the identical steps
     * when a held post is approved later — two copies of a 50k-follower fan-out
     * that drifted apart would be a genuinely nasty bug.</p>
     */
    public void publishSideEffects(PostByIdEntity post, String preview, String coverMedia) {
        UUID id = post.getId();
        UUID authorId = post.getAuthorId();
        Instant createdAt = post.getCreatedAt();

        // A reel's publish time is the moment it first became visible (inline or after moderation), never the upload.
        if ("REEL".equalsIgnoreCase(post.getPostType())) {
            try { reelMeta.ifAvailable(m -> m.markPublished(id, authorId, Instant.now())); }
            catch (Exception ex) { log.debug("[POST] reel publish time not recorded for {}: {}", id, ex.getMessage()); }
        }

        // 4. async fanout — never blocks the response
        feedTimelineService.fanoutAsync(id, authorId, createdAt, post.getPostType(),
                                       preview, coverMedia, post.getVisibility());

        // 5. async indexing — search remains eventually consistent
        postSearchService.indexAsync(post);

        // 6. hashtag + mention extraction. Done synchronously so the per-tag
        //    feed sees the post immediately and mentioned users can find it
        //    in their /mentions inbox before realtime delivery completes.
        //    The postType is threaded through so the unified content_by_tag
        //    fan-out picks ContentType.REEL vs POST correctly.
        //    Text moderation v2: a LIMITED caption puts nothing in tag pages and pings no mention (its text is
        //    never quoted outside the post itself).
        hashtagService.indexEntitiesForPost(id, authorId, post.getPostType(),
                                            Boolean.TRUE.equals(post.getLimited()) ? null : post.getTextContent(), createdAt, coverMedia);

        // 7. a repost is a share of the ORIGINAL post: friends of the reposter see "X shared this"
        if (post.getSharedPostId() != null) {
            feedSignals.shared(authorId, post.getSharedPostId(),
                    post.getTextContent() != null && !post.getTextContent().isBlank());
        }

        // 8. record on the author's activity feed.
        try {
            userActivityService.recordPostCreated(authorId, id, post.getPostType());
        } catch (Exception e) {
            log.debug("[POST] activity record skipped: {}", e.getMessage());
        }
    }

    private static String preview(String text) {
        if (text == null) return null;
        return text.length() > 280 ? text.substring(0, 280) : text;
    }

    private static String firstVideoUrl(List<String> urls, List<String> types) {
        if (urls == null || types == null) return urls == null || urls.isEmpty() ? null : urls.get(0);
        for (int i = 0; i < Math.min(urls.size(), types.size()); i++) {
            if ("VIDEO".equalsIgnoreCase(types.get(i))) return urls.get(i);
        }
        return urls.isEmpty() ? null : urls.get(0);
    }

    /** Status of a soft-deleted post. */
    public static final String DELETED = "DELETED";
    /** Status of a post an admin took down (AdminContentService). */
    static final String REMOVED = "REMOVED";

    /** A {@link ak.dev.nibras.app.post.enums.PostVisibility} name (any case), or 400 INVALID_VISIBILITY. */
    private static String validVisibility(String raw) {
        try {
            return ak.dev.nibras.app.post.enums.PostVisibility.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT)).name();
        } catch (IllegalArgumentException unknown) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException(
                    "Visibility must be PUBLIC, FOLLOWERS_ONLY or ONLY_ME.", "INVALID_VISIBILITY");
        }
    }

    /** {@code null} stays null; anything else must be an approved, public, live topic (400 otherwise). */
    private Integer usableTopic(Integer topicId) {
        if (topicId == null) return null;
        return topicLinks.validate(List.of(topicId)).get(0);
    }

    public PostByIdEntity getById(UUID postId) {
        return postByIdRepo.findById(postId).orElse(null);
    }

    /** Everything {@link #applyEdit} did, so the caller can finish the request (layout, settings, audit, events). */
    public record EditResult(PostByIdEntity post, List<String> fields, boolean changed, int removedMediaIndex, int mediaCountBefore) {
        static EditResult unchanged(PostByIdEntity p) { return new EditResult(p, List.of(), false, -1, 0); }
    }

    /**
     * Author-only partial update of one post (docs/post-actions/DESIGN.md). What it does that the old edit did not:
     * <ul>
     *   <li><b>No file swap.</b> The media list can no longer be replaced: only {@code removeMediaId} (one image, never the last)
     *       and {@code coverUrl} (a picture the author owns) touch the files.</li>
     *   <li><b>Version and race safety.</b> The write is one lightweight transaction {@code UPDATE ... IF version = ? AND status = ?}
     *       (see {@link PostLwt}). A delete, a moderation takedown or another edit that got there first makes it lose and retry, never
     *       resurrect a deleted post. {@link EditPostCommand#expectedVersion()} (the {@code If-Match} header) set and different:
     *       409 VERSION_CONFLICT. Absent: last write wins, but the version still moves.</li>
     *   <li><b>Moderation hands-off.</b> A post that is REMOVED, held or REJECTED cannot be edited by its author at all (403).</li>
     *   <li>An edit is re-moderated like a new post: a blocked edit throws before anything is written, so the old text stays.</li>
     *   <li>Tags and mentions follow the new text, except for a LIMITED caption (it appears in no tag page and pings nobody).
     *       Removed mentions leave the other person's tagged list; a newly added one gets one notification; followers get none.</li>
     * </ul>
     *
     * @return the result, or {@code null} when the post does not exist or is deleted (the caller answers 404)
     */
    public EditResult applyEdit(UUID postId, UUID actorId, EditPostCommand cmd) {
        PostByIdEntity first = postByIdRepo.findById(postId).orElse(null);
        if (first == null || DELETED.equals(first.getStatus())) return null;
        // EDIT is the author's alone: an ADMIN moderates (takedown) but never edits (RBAC policy). A post in the moderators' hands
        // (REMOVED / held / REJECTED) is not the author's to change.
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requireEdit(actorId, first.getAuthorId());
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(first.getStatus());

        String visibility = cmd.visibility() == null ? null : validVisibility(cmd.visibility());
        String newText = cmd.textContent();
        if (newText != null) {
            if ("TEXT".equalsIgnoreCase(first.getPostType()) && newText.isBlank()) {
                throw new ak.dev.nibras.app.common.exception.BadRequestException("A text post cannot be empty.", "TEXT_EMPTY");
            }
            if (newText.length() > maxTextLength()) {
                throw new ak.dev.nibras.app.common.exception.BadRequestException("That text is too long.", "TEXT_TOO_LONG");
            }
        }
        String cover = cmd.coverUrl() == null ? null : cmd.coverUrl().strip();
        if (cover != null) {
            // only OUR own canonical media path of an approved picture the author owns; what is stored is that canonical path
            String canonical = ownedAssets == null ? null : ownedAssets.canonicalCover(cover, first.getAuthorId(), first).orElse(null);
            boolean usable = canonical != null;
            if (usable && mediaGate != null && !mediaGate.unapprovedUrls(List.of(canonical)).isEmpty()) usable = false;
            if (usable) cover = canonical;
            if (!usable) throw new ak.dev.nibras.app.common.exception.BadRequestException("The cover must be one of your own pictures.", "COVER_INVALID");
        }
        boolean topicChange = Boolean.TRUE.equals(cmd.clearTopic()) || (cmd.topicId() != null && !cmd.topicId().equals(first.getTopicId()));
        Integer nextTopic = !topicChange ? null : Boolean.TRUE.equals(cmd.clearTopic()) ? null : usableTopic(cmd.topicId());

        // §5.5 re-moderation of the new words, once (a retry below must not submit them twice). A block throws here: nothing written.
        boolean textDiffers = newText != null && !newText.equals(first.getTextContent());
        boolean locationDiffers = cmd.locationName() != null && !cmd.locationName().equals(first.getLocationName());
        ModerationOutcome moderation = null;
        if (textDiffers || locationDiffers) {
            moderation = contentModeration.submitOrThrow(
                    ModerationSubmission.of(ModeratedEntityType.POST, postId.toString(), first.getAuthorId())
                            .field("body", textDiffers ? newText : first.getTextContent())
                            .field("location", locationDiffers ? cmd.locationName() : first.getLocationName())
                            .field("audio_track", first.getAudioTrackName()));
        }

        PostByIdEntity cur = first;
        for (int attempt = 0; ; attempt++) {
            long curVersion = version(cur);
            if (cmd.expectedVersion() != null && cmd.expectedVersion() != curVersion) {
                throw versionConflict(cmd.expectedVersion(), curVersion);
            }
            java.util.Map<String, Object> set = new java.util.LinkedHashMap<>();
            List<String> fields = new ArrayList<>(4);
            boolean content = false;
            int removedIndex = -1;
            String removedRef = null;
            String removedType = null;
            int countBefore = cur.getMediaUrls() == null ? 0 : cur.getMediaUrls().size();

            if (textDiffers && !newText.equals(cur.getTextContent())) { set.put("text_content", newText); fields.add("text"); content = true; }
            if (visibility != null && !visibility.equals(cur.getVisibility())) { set.put("visibility", visibility); fields.add("visibility"); }
            if (Boolean.TRUE.equals(cmd.clearLocation())) {
                if (cur.getLocationName() != null || cur.getLocationLat() != null || cur.getLocationLng() != null) {
                    set.put("location_name", null); set.put("location_lat", null); set.put("location_lng", null);
                    fields.add("location"); content = true;
                }
            } else if (cmd.locationName() != null || cmd.locationLat() != null || cmd.locationLng() != null) {
                boolean differs = false;
                if (cmd.locationName() != null && !cmd.locationName().equals(cur.getLocationName())) { set.put("location_name", cmd.locationName()); differs = true; }
                if (cmd.locationLat() != null && !cmd.locationLat().equals(cur.getLocationLat())) { set.put("location_lat", cmd.locationLat()); differs = true; }
                if (cmd.locationLng() != null && !cmd.locationLng().equals(cur.getLocationLng())) { set.put("location_lng", cmd.locationLng()); differs = true; }
                if (differs) { fields.add("location"); content = true; }
            }
            if (topicChange && !java.util.Objects.equals(nextTopic, cur.getTopicId())) { set.put("topic_id", nextTopic); fields.add("topic"); }
            if (cmd.removeMediaId() != null) {
                List<String> urls = cur.getMediaUrls();
                int idx = urls == null ? -1 : mediaIndex(cur, cmd.removeMediaId());
                if (idx < 0) throw new ak.dev.nibras.app.common.exception.BadRequestException("This post has no such photo.", "MEDIA_NOT_FOUND");
                if (urls.size() <= 1) {
                    throw new ak.dev.nibras.app.common.exception.BadRequestException(
                            "A post needs at least one photo. Delete the post instead.", "CANNOT_REMOVE_LAST_MEDIA");
                }
                List<String> nu = new ArrayList<>(urls); nu.remove(idx);
                List<String> nt = cur.getMediaTypes() == null ? null : new ArrayList<>(cur.getMediaTypes());
                if (nt != null && idx < nt.size()) removedType = nt.remove(idx);
                List<String> ni = cur.getMediaIds() == null ? null : new ArrayList<>(cur.getMediaIds());
                if (ni != null && idx < ni.size()) removedRef = ni.remove(idx);
                if (removedRef == null || removedRef.isBlank()) removedRef = urls.get(idx);
                set.put("media_urls", nu);
                if (nt != null) set.put("media_types", nt);
                if (ni != null) set.put("media_ids", ni);
                if ("VIDEO".equalsIgnoreCase(removedType)) set.put("thumbnail_url", null);     // the poster belonged to the removed video
                removedIndex = idx;
                fields.add("media"); content = true;
            }
            if (cover != null && !cover.equals(cur.getThumbnailUrl())) { set.put("thumbnail_url", cover); fields.add("cover"); content = true; }
            if (moderation != null) {
                if (moderation.limited() != Boolean.TRUE.equals(cur.getLimited())) set.put("limited", moderation.limited() ? Boolean.TRUE : null);
                if (moderation.held()) set.put("status", moderation.postStatus());
            }

            if (set.isEmpty()) {
                log.info("[POST] edit {} no-op (author={})", postId, actorId);
                return EditResult.unchanged(cur);
            }
            Instant now = Instant.now();
            set.put("updated_at", now);
            set.put("version", curVersion + 1);
            if (content) set.put("edited_at", now);

            if (postLwt.update(postId, cur.getVersion(), cur.getStatus(), set)) {
                String previousText = cur.getTextContent();
                String previousCover = cur.getThumbnailUrl();
                boolean wasLimited = Boolean.TRUE.equals(cur.getLimited());
                boolean wasPublished = servable(cur.getStatus());
                Integer previousTopic = cur.getTopicId();
                ak.dev.nibras.app.post.actions.PostLwt.applyTo(cur, set);
                if (set.containsKey("thumbnail_url") && fields.contains("cover")) trackCover(cur, previousCover);
                afterEdit(cur, previousText, wasLimited, wasPublished, previousTopic, topicChange, textDiffers, removedRef, content);
                log.info("[POST] edited {} (author={}, fields={}, v{})", postId, actorId, fields, version(cur));
                return new EditResult(cur, fields, true, removedIndex, countBefore);
            }
            // lost the race: re-read and decide again (a delete or takedown that won ends the edit)
            if (attempt >= 3) throw versionConflict(cmd.expectedVersion(), version(cur));
            cur = postByIdRepo.findById(postId).orElse(null);
            if (cur == null || DELETED.equals(cur.getStatus())) return null;
            ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
        }
    }

    /** Remembers which picture is this post's custom cover, so "Delete forever" can remove its file (and only when nobody else uses it). */
    private void trackCover(PostByIdEntity post, String previousCover) {
        if (coverRefs == null) return;
        try {
            List<String> own = post.getMediaIds() == null ? List.of() : post.getMediaIds();
            if (previousCover != null) {
                ak.dev.nibras.app.moderation.safety.MediaHoldService.assetOfUrl(previousCover).ifPresent(a -> coverRefs.release(post.getId(), a));
            }
            ak.dev.nibras.app.moderation.safety.MediaHoldService.assetOfUrl(post.getThumbnailUrl())
                    .filter(a -> !own.contains(a.toString()))
                    .ifPresent(a -> coverRefs.register(post.getId(), a));
        } catch (Exception e) {
            log.warn("[POST] cover reference of {} not recorded ({})", post.getId(), e.getClass().getSimpleName());
        }
    }

    /** The old entry point, kept for callers that only change a caption (the reel PATCH): applies, audits and announces. */
    public PostByIdEntity editPost(UUID postId, UUID actorId, EditPostCommand cmd) {
        EditResult r = applyEdit(postId, actorId, cmd);
        if (r == null) return null;
        if (r.changed()) announceEdit(r.post(), actorId, r.fields());
        return r.post();
    }

    /**
     * Counts a change that does not go through {@link #applyEdit} (layout, comments-off and other settings) as a new version, in a
     * lightweight transaction on the version and status, so a client holding the old version gets a 409 and a delete or takedown that
     * won stops the change. Does not touch {@code edited_at}: such a change never shows the "edited" label.
     *
     * @return the row after the change; null when the post is deleted or gone
     */
    public PostByIdEntity bumpVersion(UUID postId, Long expectedVersion) {
        PostByIdEntity cur = postByIdRepo.findById(postId).orElse(null);
        for (int attempt = 0; ; attempt++) {
            if (cur == null || DELETED.equals(cur.getStatus())) return null;
            ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
            long v = version(cur);
            if (expectedVersion != null && expectedVersion != v) throw versionConflict(expectedVersion, v);
            java.util.Map<String, Object> set = new java.util.LinkedHashMap<>();
            set.put("updated_at", Instant.now());
            set.put("version", v + 1);
            if (postLwt.update(postId, cur.getVersion(), cur.getStatus(), set)) {
                ak.dev.nibras.app.post.actions.PostLwt.applyTo(cur, set);
                ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
                return cur;
            }
            if (attempt >= 3) throw versionConflict(expectedVersion, v);
            cur = postByIdRepo.findById(postId).orElse(null);
        }
    }

    /** One audit row (field NAMES only) and one POST_UPDATED {postId, version} (no text) for a finished edit. Best-effort. */
    public void announceEdit(PostByIdEntity post, UUID actorId, java.util.Collection<String> fieldNames) {
        if (audit != null) audit.record(post.getId(), actorId, ak.dev.nibras.app.post.actions.PostActionAudit.EDIT, fieldNames);
        if (lifecycleEvents != null && servable(post.getStatus())) lifecycleEvents.updated(post.getId(), post.getAuthorId(), version(post));
    }

    /** Everything that follows a committed edit (all best-effort: the row is already written). */
    private void afterEdit(PostByIdEntity post, String previousText, boolean wasLimited, boolean wasPublished,
                           Integer previousTopic, boolean topicChange, boolean textChanged, String removedRef, boolean content) {
        UUID postId = post.getId();
        // a delete that landed after the edit's write: do not re-add the tag rows, counters and feed row of a deleted post (review L4)
        try {
            PostByIdEntity live = postByIdRepo.findById(postId).orElse(null);
            if (live == null || DELETED.equals(live.getStatus())) {
                ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
                return;
            }
        } catch (Exception e) { log.debug("[POST] status re-check of {} skipped ({})", postId, e.getClass().getSimpleName()); }
        boolean nowLimited = Boolean.TRUE.equals(post.getLimited());
        boolean held = !servable(post.getStatus());
        // Any saved edit can change what a guest may see (audience, caption, held status, media): always refresh the projection.
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
        if (topicChange) {
            try {
                postTopicIndex.remove(previousTopic, post.getCreatedAt(), postId);
                postTopicIndex.add(post);
            } catch (Exception e) { log.warn("[POST] topic index of {} not updated ({})", postId, e.getClass().getSimpleName()); }
        }
        // Best-effort mirror onto the profile-feed denorm row.
        try {
            postByAuthorRepo.save(PostByAuthorEntity.builder()
                    .authorId(post.getAuthorId())
                    .createdAt(post.getCreatedAt())
                    .postId(postId)
                    .postType(post.getPostType())
                    .visibility(post.getVisibility())
                    .textPreview(nowLimited ? null : preview(post.getTextContent()))
                    .mediaUrl(coverMedia(post))
                    .build());
        } catch (Exception e) {
            log.warn("[POST] profile-feed mirror update failed for {} ({})", postId, e.getClass().getSimpleName());
        }
        // A reel's cover and "edited" time also live in its viewer row.
        if ("REEL".equalsIgnoreCase(post.getPostType()) && content && reelMeta != null) {
            try {
                reelMeta.ifAvailable(m -> {
                    if (post.getThumbnailUrl() != null) m.updateSettings(postId, post.getAuthorId(), post.getThumbnailUrl(), null, null, null, null, null);
                    m.markEdited(postId, post.getAuthorId(), post.getEditedAt() == null ? Instant.now() : post.getEditedAt());
                });
            } catch (Exception e) { log.debug("[POST] reel row of {} not updated ({})", postId, e.getClass().getSimpleName()); }
        }
        // The removed photo's files go (dedup-safe), after the row no longer points at them.
        if (removedRef != null) {
            try {
                UUID asset = null;
                try { asset = UUID.fromString(removedRef); } catch (IllegalArgumentException ignored) { /* a legacy URL */ }
                if (asset != null) mediaIngest.deleteAsset(asset);
                else mediaIngest.deleteByStorageKey(keyFromProxyUrl(removedRef));
            } catch (Exception e) { log.warn("[POST] removed photo of {} not queued for deletion ({})", postId, e.getClass().getSimpleName()); }
        }

        // Publication side effects must not run for text that has not cleared, and a LIMITED caption writes its text into no tag
        // page or mention inbox (create passes null for it; the old edit re-indexed it regardless: fixed here).
        if (held) {
            if (wasPublished && !wasLimited && textChanged) {
                try { hashtagService.clearEntitiesForPost(postId, previousText, post.getCreatedAt()); }
                catch (Exception e) { log.warn("[POST] tag withdrawal failed for held edit {} ({})", postId, e.getClass().getSimpleName()); }
            }
            if (wasPublished) {
                try { postSearchService.deleteAsync(postId); }
                catch (Exception e) { log.warn("[POST] de-index failed for held edit {} ({})", postId, e.getClass().getSimpleName()); }
            }
            log.info("[POST] edit {} held ({}), publication deferred", postId, post.getStatus());
            return;
        }
        try { postSearchService.indexAsync(post); }
        catch (Exception e) { log.warn("[POST] search index failed for edited {} ({})", postId, e.getClass().getSimpleName()); }
        try {
            if (nowLimited) {
                if (!wasLimited) hashtagService.clearEntitiesForPost(postId, previousText, post.getCreatedAt());   // newly limited: out of the tag pages
            } else if (wasLimited) {
                hashtagService.indexEntitiesForPost(postId, post.getAuthorId(), post.getPostType(),
                        post.getTextContent(), post.getCreatedAt(), coverMedia(post));                              // no longer limited: appears now
            } else if (textChanged) {
                hashtagService.reindexEntitiesForPost(postId, post.getAuthorId(), post.getPostType(),
                        previousText, post.getTextContent(), post.getCreatedAt(), coverMedia(post));
            }
        } catch (Exception e) {
            log.warn("[POST] tag re-index failed for {} ({})", postId, e.getClass().getSimpleName());
        }
    }

    private static boolean servable(String status) {
        return status == null || "PUBLISHED".equalsIgnoreCase(status) || "ARCHIVED".equalsIgnoreCase(status);
    }

    private static long version(PostByIdEntity p) { return p.getVersion() == null ? 0L : p.getVersion(); }

    private static ak.dev.nibras.app.common.exception.AppException versionConflict(Long expected, long current) {
        return new ak.dev.nibras.app.common.exception.AppException(
                "This post changed on another device. Reload it and edit again.",
                org.springframework.http.HttpStatus.CONFLICT, "VERSION_CONFLICT",
                java.util.Map.of("expectedVersion", expected == null ? current : expected, "currentVersion", current));
    }

    /** Where a photo (by media id or URL) sits in a post's media list; -1 when it is not there. */
    public int mediaIndexOf(PostByIdEntity p, String idOrUrl) { return mediaIndex(p, idOrUrl); }

    private static int mediaIndex(PostByIdEntity p, String idOrUrl) {
        List<String> ids = p.getMediaIds(), urls = p.getMediaUrls();
        if (urls == null) return -1;
        for (int i = 0; i < urls.size(); i++) if (ids != null && i < ids.size() && idOrUrl.equals(ids.get(i))) return i;
        for (int i = 0; i < urls.size(); i++) if (idOrUrl.equals(urls.get(i))) return i;
        return -1;
    }

    private static String coverMedia(PostByIdEntity p) {
        return "REEL".equalsIgnoreCase(p.getPostType())
                ? firstVideoUrl(p.getMediaUrls(), p.getMediaTypes())
                : (p.getMediaUrls() == null || p.getMediaUrls().isEmpty() ? null : p.getMediaUrls().get(0));
    }

    private int maxTextLength() { return maxTextLength > 0 ? maxTextLength : 10_000; }
    private int retentionDays() { return retentionDays > 0 ? retentionDays : 30; }

    /**
     * Re-runs only the side effects an <em>edit</em> needs when its moderation
     * hold clears: search re-index and tag/mention extraction.
     *
     * <p>Deliberately not {@link #publishSideEffects}. The post already published
     * once, so every follower holds a {@code feed_by_user} row; re-running the
     * fan-out would duplicate it across up to 50,000 rows and fire a second
     * POST_NEW notification for each. Only the stores that keep their own copy of
     * the text are stale.</p>
     */
    public void republishEditedText(PostByIdEntity post, String coverMedia) {
        postSearchService.indexAsync(post);
        try {
            // The pre-edit tag rows were withdrawn when the edit was held, so this
            // is an add rather than a diff — passing the new text as both sides of
            // a reindex would be a no-op.
            hashtagService.indexEntitiesForPost(post.getId(), post.getAuthorId(), post.getPostType(),
                                                post.getTextContent(), post.getCreatedAt(), coverMedia);
        } catch (Exception e) {
            log.warn("[POST] tag re-extraction failed for released edit {}: {}",
                     post.getId(), e.getMessage());
        }
    }

    public enum DeleteOutcome { DELETED, ALREADY_DELETED }

    /**
     * The author deletes a post: it is HIDDEN, not destroyed (docs/post-actions/DESIGN.md). Status DELETED with {@code deleted_at},
     * {@code purge_after} (+30 days) and {@code status_before_delete}, written in one lightweight transaction, so an edit racing it
     * cannot resurrect the post. The post leaves the profile grid, the reels list, search, tag and mention pages, topic index and
     * guest pages at once, and appears in the author's "Recently deleted". Its comments, reactions, saves, counters and files STAY
     * (every read path treats a DELETED post as missing) until {@link ak.dev.nibras.app.post.actions.PostPurgeJob} or
     * "Delete forever" purges them.
     *
     * <p>Idempotent: deleting a post that is already deleted is {@link DeleteOutcome#ALREADY_DELETED}. A post in the moderators'
     * hands (REMOVED / held / REJECTED) cannot be deleted by its author: that would destroy the evidence (403).</p>
     *
     * @throws ak.dev.nibras.app.common.exception.ResourceNotFoundException the post does not exist
     * @throws ak.dev.nibras.app.common.exception.ForbiddenException        {@code actorId} is not the author, or moderators hold the post
     */
    public DeleteOutcome deletePost(UUID postId, UUID actorId) {
        PostByIdEntity cur = postByIdRepo.findById(postId)
                .orElseThrow(() -> new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId));
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requireDelete(actorId, cur.getAuthorId());
        if (DELETED.equals(cur.getStatus())) return DeleteOutcome.ALREADY_DELETED;
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
        boolean done = softDelete(cur, true);
        if (done && audit != null) audit.record(postId, actorId, ak.dev.nibras.app.post.actions.PostActionAudit.DELETE, List.of());
        return done ? DeleteOutcome.DELETED : DeleteOutcome.ALREADY_DELETED;
    }

    /**
     * SYSTEM hard delete, with no actor: a cancelled upload (publish-job cancel) and nothing else. The post is hidden exactly as
     * above, then purged at once in the background; it never enters "Recently deleted". Not reachable from any route.
     */
    public boolean purgeNow(UUID postId) {
        PostByIdEntity cur = postByIdRepo.findById(postId).orElse(null);
        if (cur == null) return false;
        if (!DELETED.equals(cur.getStatus())) softDelete(cur, false);
        // the queue row is what makes the daily job finish a purge whose background run fails
        if (cur.getAuthorId() != null) purgeQueue.schedule(postId, cur.getAuthorId(), Instant.now());
        purger.purgeAsync(postId, false);
        return true;
    }

    /** The LWT flip plus the "disappear everywhere" steps. false: somebody else deleted it first. */
    private boolean softDelete(PostByIdEntity first, boolean toTrash) {
        UUID postId = first.getId();
        PostByIdEntity cur = first;
        Instant now = Instant.now();
        if (toTrash && cur.getAuthorId() != null && !DELETED.equals(cur.getStatus())) {
            // BEFORE the status flips: a deleted post must never be left without its purge-queue row (review M6). If this fails the
            // delete fails and nothing is hidden; if the flip below then loses a race, the stray row is dropped by the job (claim).
            purgeQueue.schedule(postId, cur.getAuthorId(), now.plus(java.time.Duration.ofDays(retentionDays())));
        }
        for (int attempt = 0; ; attempt++) {
            if (DELETED.equals(cur.getStatus())) return false;
            if (toTrash) ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
            java.util.Map<String, Object> set = new java.util.LinkedHashMap<>();
            set.put("status", DELETED);
            set.put("status_before_delete", cur.getStatus() == null ? "PUBLISHED" : cur.getStatus());
            set.put("deleted_at", now);
            set.put("purge_after", now.plus(java.time.Duration.ofDays(retentionDays())));
            set.put("updated_at", now);
            set.put("version", version(cur) + 1);
            if (postLwt.update(postId, cur.getVersion(), cur.getStatus(), set)) {
                ak.dev.nibras.app.post.actions.PostLwt.applyTo(cur, set);
                break;
            }
            if (attempt >= 3) throw versionConflict(null, version(cur));
            cur = postByIdRepo.findById(postId).orElse(null);
            if (cur == null) return false;
        }
        hideEverywhere(cur, toTrash);
        log.info("[POST] soft-deleted {} (author={}); its comments, reactions, saves and files stay until the purge", postId, cur.getAuthorId());
        return true;
    }

    private void hideEverywhere(PostByIdEntity c, boolean toTrash) {
        UUID postId = c.getId();
        if (c.getAuthorId() != null && c.getCreatedAt() != null) {
            try { postByAuthorRepo.deleteRow(c.getAuthorId(), c.getCreatedAt(), postId); }
            catch (Exception e) { log.warn("[POST] profile-feed cleanup failed for {} ({})", postId, e.getClass().getSimpleName()); }
            if ("REEL".equalsIgnoreCase(c.getPostType())) {
                try { reelsByDayRepo.deleteRow(dayBucket(c.getCreatedAt()), c.getCreatedAt(), postId); }
                catch (Exception e) { log.warn("[POST] reels list cleanup failed for {} ({})", postId, e.getClass().getSimpleName()); }
            }
        }
        if (toTrash && c.getAuthorId() != null) {
            try {
                deletedIndex.save(ak.dev.nibras.app.post.cassandra.entity.DeletedPostByAuthorEntity.builder()
                        .authorId(c.getAuthorId()).deletedAt(c.getDeletedAt()).postId(postId)
                        .postType(c.getPostType()).thumbnailUrl(trashThumbnail(c)).purgeAfter(c.getPurgeAfter()).build());
            } catch (Exception e) {
                // the post is hidden either way; without these rows it is simply not listed and the owner cannot restore it
                log.error("[POST] recently-deleted rows of {} not written ({})", postId, e.getClass().getSimpleName());
            }
        }
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
        try { postTopicIndex.remove(c.getTopicId(), c.getCreatedAt(), postId); }
        catch (Exception e) { log.warn("[POST] topic index cleanup failed for {} ({})", postId, e.getClass().getSimpleName()); }
        feedSignals.postRemoved(postId);
        try { postSearchService.deleteAsync(postId); }
        catch (Exception e) { log.warn("[POST] search delete failed for {} ({})", postId, e.getClass().getSimpleName()); }
        // Tag pages, tag counters and mention lists: gone while it is deleted, back on a restore (counts move once each way).
        try { hashtagService.clearEntitiesForPost(postId, c.getTextContent(), c.getCreatedAt()); }
        catch (Exception e) { log.warn("[POST] tag cleanup failed for {} ({})", postId, e.getClass().getSimpleName()); }

        // Reels: a deleted reel cannot be unpinned by its owner any more, so a kept pin would hold one of their pin slots.
        if ("REEL".equalsIgnoreCase(c.getPostType()) && reelMeta != null) {
            try {
                reelMeta.ifAvailable(m -> m.one(postId).filter(meta -> meta.pinnedAt() != null)
                        .ifPresent(meta -> m.setPinned(postId, meta.authorId(), false)));
            } catch (Exception e) {
                log.debug("[POST] reel unpin skipped for {} ({})", postId, e.getClass().getSimpleName());
            }
        }
        evictUserStats(c.getAuthorId());
        if (lifecycleEvents != null) lifecycleEvents.deleted(postId, c.getAuthorId(), version(c));
    }

    /** The thumbnail shown in "Recently deleted": the poster, else the first picture. No text. */
    private static String trashThumbnail(PostByIdEntity c) {
        if (c.getThumbnailUrl() != null) return c.getThumbnailUrl();
        return c.getMediaUrls() == null || c.getMediaUrls().isEmpty() ? null : c.getMediaUrls().get(0);
    }

    private static String dayBucket(Instant createdAt) {
        return createdAt.atZone(ZoneOffset.UTC).toLocalDate().toString();
    }

    private void evictUserStats(UUID authorId) {
        if (cacheManager == null || authorId == null) return;
        try {
            org.springframework.cache.Cache c = cacheManager.getCache("user-stats");
            if (c != null) c.evict(authorId);
        } catch (Exception e) { log.debug("[POST] user-stats cache not evicted ({})", e.getClass().getSimpleName()); }
    }

    /**
     * Restore from "Recently deleted": the status the post had before the delete, same date and place (it keeps its
     * {@code created_at}; followers' feed rows were never removed and no new fan-out or notification is sent). Idempotent: a post
     * that is already live is returned as it is. A post that was purged (or deleted before this feature, whose comments are gone),
     * or that its author deleted forever, is gone: 404.
     */
    public PostByIdEntity restorePost(UUID postId, UUID actorId) {
        PostByIdEntity cur = postByIdRepo.findById(postId)
                .orElseThrow(() -> new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId));
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requireRestore(actorId, cur.getAuthorId());
        if (!DELETED.equals(cur.getStatus())) {
            ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
            return cur;                                                   // already live: nothing to do
        }
        for (int attempt = 0; ; attempt++) {
            if (cur.getStatusBeforeDelete() == null || Boolean.TRUE.equals(cur.getModeratorHold())) {
                throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
            }
            Instant now = Instant.now();
            java.util.Map<String, Object> set = new java.util.LinkedHashMap<>();
            set.put("status", cur.getStatusBeforeDelete());
            set.put("status_before_delete", null);
            set.put("deleted_at", null);
            set.put("purge_after", null);
            set.put("updated_at", now);
            set.put("version", version(cur) + 1);
            Instant deletedAt = cur.getDeletedAt();
            if (postLwt.update(postId, cur.getVersion(), DELETED, set)) {
                ak.dev.nibras.app.post.actions.PostLwt.applyTo(cur, set);
                afterRestore(cur, deletedAt);
                if (audit != null) audit.record(postId, actorId, ak.dev.nibras.app.post.actions.PostActionAudit.RESTORE, List.of());
                log.info("[POST] restored {} (author={})", postId, actorId);
                return cur;
            }
            if (attempt >= 3) throw versionConflict(null, version(cur));
            cur = postByIdRepo.findById(postId).orElse(null);
            if (cur == null) throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);
            if (!DELETED.equals(cur.getStatus())) return cur;             // a double tap: the other request restored it
        }
    }

    private void afterRestore(PostByIdEntity c, Instant deletedAt) {
        UUID postId = c.getId();
        boolean limited = Boolean.TRUE.equals(c.getLimited());
        String cover = coverMedia(c);
        try {
            postByAuthorRepo.save(PostByAuthorEntity.builder().authorId(c.getAuthorId()).createdAt(c.getCreatedAt()).postId(postId)
                    .postType(c.getPostType()).visibility(c.getVisibility())
                    .textPreview(limited ? null : preview(c.getTextContent())).mediaUrl(cover).build());
            if ("REEL".equalsIgnoreCase(c.getPostType())) {
                reelsByDayRepo.save(ReelsByDayEntity.builder().dayBucket(dayBucket(c.getCreatedAt())).createdAt(c.getCreatedAt())
                        .postId(postId).authorId(c.getAuthorId()).textPreview(limited ? null : preview(c.getTextContent())).mediaUrl(cover).build());
            }
        } catch (Exception e) {
            log.warn("[POST] feed rows of restored {} not re-written ({})", postId, e.getClass().getSimpleName());
        }
        try { postTopicIndex.add(c); } catch (Exception e) { log.warn("[POST] topic index of restored {} failed ({})", postId, e.getClass().getSimpleName()); }
        try { postSearchService.indexAsync(c); }
        catch (Exception e) { log.warn("[POST] search index of restored {} failed ({})", postId, e.getClass().getSimpleName()); }
        if (!limited) {
            try {
                // old and new text are the same: nothing is cleared, the tag rows and counters come back once, and nobody is pinged again
                hashtagService.reindexEntitiesForPost(postId, c.getAuthorId(), c.getPostType(), c.getTextContent(), c.getTextContent(), c.getCreatedAt(), cover);
            } catch (Exception e) { log.warn("[POST] tags of restored {} not re-indexed ({})", postId, e.getClass().getSimpleName()); }
        }
        try {
            if (c.getAuthorId() != null && deletedAt != null) deletedIndex.deleteRow(c.getAuthorId(), deletedAt, postId);
            purgeQueue.cancel(postId);
        } catch (Exception e) { log.warn("[POST] recently-deleted rows of {} not removed ({})", postId, e.getClass().getSimpleName()); }
        ak.dev.nibras.app.guest.events.GuestPurge.post(guestPurge, postId);
        evictUserStats(c.getAuthorId());
        if (lifecycleEvents != null) lifecycleEvents.restored(postId, c.getAuthorId(), version(c));
    }

    /** "Delete forever": only for a post already in Recently deleted; see {@link ak.dev.nibras.app.post.actions.PostPurgeService#deleteForever}. */
    public void deleteForever(UUID postId, UUID actorId) {
        PostByIdEntity cur = postByIdRepo.findById(postId)
                .orElseThrow(() -> new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId));
        ak.dev.nibras.app.common.security.ContentAccessPolicy.requirePurge(actorId, cur.getAuthorId());
        if (!DELETED.equals(cur.getStatus())) {
            ak.dev.nibras.app.common.security.ContentAccessPolicy.requireNotLockedByModeration(cur.getStatus());
            throw new ak.dev.nibras.app.common.exception.ResourceNotFoundException("Post", "id", postId);   // a live post is not in the list
        }
        if (cur.getStatusBeforeDelete() == null) return;                    // purged already (or hidden for the moderators): idempotent
        purger.deleteForever(cur, Instant.now());
    }

    /** One page of Recently deleted; {@code next} is the cursor of the following page, null at the end. */
    public record DeletedPage(List<PostByIdEntity> items, Instant next) { }

    /** The owner's Recently deleted, newest deletion first. Rows whose post is no longer a restorable DELETED one are skipped. */
    public DeletedPage recentlyDeleted(UUID authorId, Instant cursor, int pageSize) {
        List<ak.dev.nibras.app.post.cassandra.entity.DeletedPostByAuthorEntity> rows = cursor == null
                ? deletedIndex.firstPage(authorId, pageSize) : deletedIndex.nextPage(authorId, cursor, pageSize);
        List<PostByIdEntity> out = new ArrayList<>(rows.size());
        for (var row : rows) {
            PostByIdEntity p = postByIdRepo.findById(row.getPostId()).orElse(null);
            if (p == null || !DELETED.equals(p.getStatus()) || p.getStatusBeforeDelete() == null
                    || Boolean.TRUE.equals(p.getModeratorHold()) || !authorId.equals(p.getAuthorId())) continue;
            out.add(p);
        }
        Instant next = rows.size() >= pageSize && !rows.isEmpty() ? rows.get(rows.size() - 1).getDeletedAt() : null;
        return new DeletedPage(out, next);
    }

    /** {@code …/api/v1/media/{key}} → {@code key}; null for foreign URLs. */
    private static String keyFromProxyUrl(String url) {
        if (url == null) return null;
        int idx = url.indexOf("/api/v1/media/");
        return idx < 0 ? null : url.substring(idx + "/api/v1/media/".length());
    }

    public List<PostByAuthorEntity> profileFeed(UUID authorId, int pageSize) {
        return postByAuthorRepo.firstPage(authorId, pageSize);
    }

    public List<PostByAuthorEntity> profileFeedAfter(UUID authorId, Instant cursor, int pageSize) {
        return postByAuthorRepo.nextPage(authorId, cursor, pageSize);
    }

    /** A single author's reels, newest first, cursor-paginated (for the profile Reels tab). */
    public List<PostByAuthorEntity> reelsByAuthor(UUID authorId, int pageSize) {
        return postByAuthorRepo.reelsByAuthor(authorId, pageSize);
    }

    public List<PostByAuthorEntity> reelsByAuthorAfter(UUID authorId, Instant cursor, int pageSize) {
        return postByAuthorRepo.reelsByAuthorAfter(authorId, cursor, pageSize);
    }

    public List<ReelsByDayEntity> reelsForDay(String day, int pageSize) {
        return reelsByDayRepo.firstPage(day, pageSize);
    }

    public record CreatePostCommand(
            UUID authorId,
            String postType,
            String visibility,
            /** The text. {@code body} (the v1 contract name), {@code text} and {@code content} are accepted too. */
            @com.fasterxml.jackson.annotation.JsonAlias({"body", "text", "content"})
            String textContent,
            String audioTrackUrl,
            String audioTrackName,
            String locationName,
            Double locationLat,
            Double locationLng,
            UUID   sharedPostId,
            String shareLink,
            List<String> mediaUrls,
            List<String> mediaTypes,
            /** Optional — media_assets ids index-aligned with mediaUrls ("" for
             *  entries that didn't go through the pipeline). JSON callers pass null. */
            List<String> mediaIds,
            /** Optional — server-generated poster frame for the first VIDEO
             *  media (multipart create fills it; JSON callers may omit it). */
            String thumbnailUrl,
            /** Optional — when set, this post is registered as a use of the
             *  sound library entry, incrementing its use_count. */
            UUID   soundId,
            /** Optional — the topic the post is filed under ({@code topics.id}). */
            Integer topicId
    ) {}

    /**
     * What an edit may change (docs/post-actions/DESIGN.md). Every field is nullable; a {@code null} field is left untouched.
     * There is deliberately NO media list here: a post's photos and video can never be replaced, only one photo removed
     * ({@link #removeMediaId}) or the cover picked ({@link #coverUrl}, a picture the author owns).
     *
     * <p>{@link #textContent} accepts the JSON keys {@code textContent}, {@code text}, {@code content}, {@code body} and
     * {@code caption}; the strict per-type check of what a client may send lives in {@code PostEditPolicy}.</p>
     */
    public record EditPostCommand(
            @com.fasterxml.jackson.annotation.JsonAlias({"text", "content", "body", "caption"})
            String textContent,
            String visibility,
            String locationName,
            Double locationLat,
            Double locationLng,
            /** {@code true}: remove the place from the post. */
            Boolean clearLocation,
            /** Move the post to another topic. */
            Integer topicId,
            /** {@code true}: take the post out of its topic. */
            Boolean clearTopic,
            /** One photo of a post with several: its media id (or, for an old post without ids, its URL). Never the last one. */
            String removeMediaId,
            /** The cover picture (video, reel): an image the author owns. */
            String coverUrl,
            /** The {@code If-Match} version the client edited; null = last write wins. */
            Long expectedVersion
    ) {
        /** A caption-only edit (the reel PATCH). */
        public static EditPostCommand caption(String text) {
            return new EditPostCommand(text, null, null, null, null, null, null, null, null, null, null);
        }

        /** The same command carrying the client's {@code If-Match} version. */
        public EditPostCommand withExpectedVersion(Long v) {
            return new EditPostCommand(textContent, visibility, locationName, locationLat, locationLng, clearLocation,
                    topicId, clearTopic, removeMediaId, coverUrl, v);
        }
    }
}
