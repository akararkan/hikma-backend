package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentReactionEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.common.messages.PostMessages;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentReactionRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByUserRepository;
import ak.dev.nibras.app.post.realtime.PostRealtimeEvent;
import ak.dev.nibras.app.post.realtime.PostRealtimeEventType;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Toggle-like reactions for both posts and comments, backed by Cassandra.
 *
 * Single-reaction-type rule (project convention "academic not entertainment"):
 * we don't track which emoji was used — presence of the row IS the like.
 *
 * Write path is dual-table per project schema:
 *   • reactions_by_post   ← "did user U react to post P?" (point read)
 *   • reactions_by_user   ← user's history feed (newest first)
 *   • post_counters       ← +1/-1 on the reaction_count counter
 *
 * Race correctness:
 *   The toggle path uses Cassandra LWT — {@code INSERT … IF NOT EXISTS} on
 *   like, {@code DELETE … IF EXISTS} on unlike. The {@code wasApplied()}
 *   result tells us whether THIS request actually flipped the row, so the
 *   counter increment / decrement only fires on the winning request. Two
 *   concurrent likes from the same user no longer double-bump the counter.
 *   LWT costs one extra Paxos round-trip vs. a regular write — acceptable
 *   for like-toggle frequency, and the integrity tradeoff is worth it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CassandraReactionService {

    private final ReactionByPostRepository  reactionByPostRepo;
    private final ReactionByUserRepository  reactionByUserRepo;
    private final CommentReactionRepository commentReactionRepo;
    private final CounterService            counterService;
    private final PostRealtimePublisher     realtimePublisher;
    private final PostByIdRepository        postRepo;
    private final CommentLookupRepository   commentLookupRepo;
    private final UserRepository            userRepo;
    private final CassandraNotificationService notificationService;
    private final CqlOperations             cqlOperations;
    private final AuthorAffinityService     affinityService;
    /** Feed v2: turns the like into social context + learned topic interest (asynchronous, best-effort). */
    private final FeedSignals               feedSignals;
    /**
     * Your activity (docs/activity-manage/): "comments I liked, newest first", written next to every comment like and removed next
     * to every unlike. Optional like the other late additions (absent in unit tests); a failed write never fails the like and the
     * backfill repairs it.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository commentReactionByUserRepo;

    private void indexCommentLike(UUID userId, Instant at, UUID commentId, UUID postId) {
        if (commentReactionByUserRepo == null || userId == null || at == null) return;
        try {
            commentReactionByUserRepo.save(ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserEntity.builder()
                    .userId(userId).createdAt(at).commentId(commentId).postId(postId).build());
        } catch (RuntimeException e) {
            log.warn("[REACT] my-comment-likes index not written ({})", e.getClass().getSimpleName());
        }
    }

    private void unindexCommentLike(UUID userId, Instant at, UUID commentId) {
        if (commentReactionByUserRepo == null || userId == null || at == null) return;
        try {
            commentReactionByUserRepo.deleteRow(userId, at, commentId);
        } catch (RuntimeException e) {
            log.warn("[REACT] my-comment-likes index row not removed ({})", e.getClass().getSimpleName());
        }
    }

    // ── POSTS ────────────────────────────────────────────────────────────────

    /**
     * Toggle a user's like on a post. LWT-guarded so two concurrent toggles
     * from the same user can never both apply: only the request whose
     * {@code IF NOT EXISTS} / {@code IF EXISTS} clause was applied owns the
     * counter delta and the broadcast.
     *
     * @return true if the post is liked AFTER the call, false if it's unliked.
     */
    public boolean togglePostReaction(UUID postId, UUID userId) {
        Optional<ReactionByPostEntity> existing = reactionByPostRepo.find(postId, userId);

        if (existing.isPresent()) {
            ReactionByPostEntity prior = existing.get();
            boolean removed = cqlOperations.execute(
                    "DELETE FROM reactions_by_post WHERE post_id = ? AND user_id = ? IF EXISTS",
                    postId, userId);
            if (!removed) {
                // Lost the race: a concurrent toggle already removed the row.
                // No counter change, no broadcast — state is unliked.
                return false;
            }
            reactionByUserRepo.delete(userId, prior.getCreatedAt(), postId);
            counterService.decrementPostReactions(postId);
            broadcastPostReaction(postId, userId, PostRealtimeEventType.REACTION_REMOVED);
            feedSignals.unliked(userId, postId);
            return false;
        }

        addPostReaction(postId, userId);
        return true;
    }

    /**
     * Idempotent "this user likes this post". The LWT {@code INSERT … IF NOT EXISTS} is the only decision
     * (no read-then-write window), so two concurrent or repeated requests record exactly one like and only the
     * winner bumps the counter, broadcasts and notifies (feed spec acceptance #25).
     *
     * @return true when THIS call created the like, false when it already existed
     */
    public boolean addPostReaction(UUID postId, UUID userId) {
        return addPostReaction(postId, userId, Instant.now(), true);
    }

    /**
     * The one like path. {@code notify} is false only for "Undo unlike" (docs/activity-manage/): the person already liked this once, so
     * the author is not told again and the affinity score is not raised a second time; everything else (row, by-user history row with
     * the ORIGINAL time, counter, realtime, feed signal) is exactly a like.
     */
    private boolean addPostReaction(UUID postId, UUID userId, Instant at, boolean notify) {
        boolean inserted = cqlOperations.execute(
                "INSERT INTO reactions_by_post (post_id, user_id, created_at) " +
                        "VALUES (?, ?, ?) IF NOT EXISTS",
                postId, userId, at);
        if (!inserted) return false;   // already liked: the other request owns the side effects
        reactionByUserRepo.save(ReactionByUserEntity.builder()
                .userId(userId).createdAt(at).postId(postId).build());
        counterService.incrementPostReactions(postId);
        broadcastPostReaction(postId, userId, PostRealtimeEventType.REACTION_ADDED);
        if (notify) {
            notifyPostReaction(postId, userId);
            affinityService.recordForPost(userId, postId, AuthorAffinityService.WEIGHT_REACTION);
        }
        feedSignals.liked(userId, postId);
        return true;
    }

    /**
     * "Undo" of an unlike (docs/activity-manage/): the like comes back with its original time ({@code likedAt}, never in the future),
     * with no notification and no affinity weight. @return true when this call created the like.
     */
    public boolean restorePostReaction(UUID postId, UUID userId, Instant likedAt) {
        return addPostReaction(postId, userId, clampLikeTime(likedAt), false);
    }

    /** "Undo" of a comment unlike: same rules as {@link #restorePostReaction}. @return true when this call created the like. */
    public boolean restoreCommentReaction(UUID commentId, UUID postId, UUID userId, Instant likedAt) {
        Instant at = clampLikeTime(likedAt);
        boolean inserted = cqlOperations.execute(
                "INSERT INTO comment_reactions_by_comment (comment_id, user_id, created_at) " +
                        "VALUES (?, ?, ?) IF NOT EXISTS",
                commentId, userId, at);
        if (!inserted) return false;
        indexCommentLike(userId, at, commentId, postId);
        counterService.incrementCommentReactions(commentId);
        broadcastCommentReaction(postId, commentId, userId, PostRealtimeEventType.COMMENT_REACTION_ADDED);
        return true;
    }

    /** Millisecond precision (Cassandra's), never after now; a missing time means now. */
    static Instant clampLikeTime(Instant likedAt) {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        if (likedAt == null) return now;
        Instant t = likedAt.truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        return t.isAfter(now) ? now : t;
    }

    public boolean hasUserReacted(UUID postId, UUID userId) {
        return reactionByPostRepo.find(postId, userId).isPresent();
    }

    public List<ReactionByUserEntity> recentForUser(UUID userId, int pageSize) {
        return reactionByUserRepo.recent(userId, pageSize);
    }

    // ── COMMENTS ─────────────────────────────────────────────────────────────

    /** Idempotent unlike — no-op if the user isn't currently liking this comment. */
    public void removeCommentReaction(UUID commentId, UUID postId, UUID userId) {
        Optional<CommentReactionEntity> prior = commentReactionRepo.find(commentId, userId);
        if (prior.isEmpty()) return;
        boolean removed = cqlOperations.execute(
                "DELETE FROM comment_reactions_by_comment " +
                        "WHERE comment_id = ? AND user_id = ? IF EXISTS",
                commentId, userId);
        if (!removed) return;   // lost the race
        unindexCommentLike(userId, prior.get().getCreatedAt(), commentId);
        counterService.decrementCommentReactions(commentId);
        broadcastCommentReaction(postId, commentId, userId,
                                 PostRealtimeEventType.COMMENT_REACTION_REMOVED);
    }

    /** Idempotent unlike for a post. */
    public void removePostReaction(UUID postId, UUID userId) {
        if (!hasUserReacted(postId, userId)) return;
        togglePostReaction(postId, userId);   // flips true → false (LWT-guarded)
    }

    /**
     * Toggle a user's like on a comment. LWT-guarded — see
     * {@link #togglePostReaction(UUID, UUID)} for the race-correctness notes.
     */
    public boolean toggleCommentReaction(UUID commentId, UUID postId, UUID userId) {
        Optional<CommentReactionEntity> existing = commentReactionRepo.find(commentId, userId);

        if (existing.isPresent()) {
            boolean removed = cqlOperations.execute(
                    "DELETE FROM comment_reactions_by_comment " +
                            "WHERE comment_id = ? AND user_id = ? IF EXISTS",
                    commentId, userId);
            if (!removed) return false;   // lost the race; state already unliked
            unindexCommentLike(userId, existing.get().getCreatedAt(), commentId);
            counterService.decrementCommentReactions(commentId);
            broadcastCommentReaction(postId, commentId, userId,
                                     PostRealtimeEventType.COMMENT_REACTION_REMOVED);
            return false;
        }

        Instant now = Instant.now();
        boolean inserted = cqlOperations.execute(
                "INSERT INTO comment_reactions_by_comment (comment_id, user_id, created_at) " +
                        "VALUES (?, ?, ?) IF NOT EXISTS",
                commentId, userId, now);
        if (!inserted) return true;       // lost the race; state already liked
        indexCommentLike(userId, now, commentId, postId);
        counterService.incrementCommentReactions(commentId);
        broadcastCommentReaction(postId, commentId, userId,
                                 PostRealtimeEventType.COMMENT_REACTION_ADDED);
        notifyCommentReaction(commentId, userId);
        return true;
    }

    // ── Notification fan-out (async — enrichment runs on the executor) ─────
    // We hand a Supplier to deliverAsync(Supplier) so the post/user reads
    // happen on the background thread, not the request thread. A viral post
    // taking 100 likes/sec used to hammer its own posts_by_id partition 100
    // times/sec from the inbound request threads; now those reads are out
    // of the user-facing path entirely.

    private void notifyPostReaction(UUID postId, UUID actorId) {
        notificationService.deliverAsync(() -> {
            PostByIdEntity post = postRepo.findById(postId).orElse(null);
            if (post == null || post.getAuthorId() == null) return null;
            String label = actorLabel(actorId);
            return new CassandraNotificationService.DeliverRequest(
                    post.getAuthorId(),
                    NotificationKind.POST_REACTED,
                    PostMessages.NOTIF_POST_REACTED_TITLE,
                    PostMessages.NOTIF_POST_REACTED_BODY.formatted(label),
                    actorId,
                    "Post", postId,
                    "POST_REACTED:" + postId
            );
        });
    }

    private void notifyCommentReaction(UUID commentId, UUID actorId) {
        notificationService.deliverAsync(() -> {
            CommentLookupEntity meta = commentLookupRepo.findById(commentId).orElse(null);
            if (meta == null || meta.getAuthorId() == null) return null;
            String label = actorLabel(actorId);
            return new CassandraNotificationService.DeliverRequest(
                    meta.getAuthorId(),
                    NotificationKind.POST_COMMENT_REACTED,
                    PostMessages.NOTIF_POST_COMMENT_REACTED_TITLE,
                    PostMessages.NOTIF_POST_COMMENT_REACTED_BODY.formatted(label),
                    actorId,
                    "Comment", commentId,
                    "POST_COMMENT_REACTED:" + commentId
            );
        });
    }

    /** Renders "@username" or falls back to "Someone" — used in body text. */
    private String actorLabel(UUID actorId) {
        if (actorId == null) return "Someone";
        return userRepo.findById(actorId)
                .map(User::getUsername)
                .map(u -> "@" + u)
                .orElse("Someone");
    }

    // ── realtime ─────────────────────────────────────────────────────────────

    // Counter columns are eventually consistent in Cassandra: re-reading right
    // after an UPDATE can return a stale value, so we don't include a fresh
    // count in realtime events. Clients apply the +1 / -1 delta locally from
    // the event type and reconcile with the canonical count on the next REST
    // fetch. This also removes one synchronous Cassandra read per toggle.
    private void broadcastPostReaction(UUID postId, UUID actorId, PostRealtimeEventType type) {
        if (type == null) return;
        try {
            realtimePublisher.publish(postId, PostRealtimeEvent.builder()
                    .eventType(type)
                    .postId(postId)
                    .actorId(actorId)
                    .reactionType("LIKE")
                    .build());
        } catch (Exception e) {
            log.debug("[REACT] realtime broadcast skipped: {}", e.getMessage());
        }
    }

    private void broadcastCommentReaction(UUID postId, UUID commentId, UUID actorId,
                                          PostRealtimeEventType type) {
        try {
            realtimePublisher.publish(postId, PostRealtimeEvent.builder()
                    .eventType(type)
                    .postId(postId)
                    .commentId(commentId)
                    .actorId(actorId)
                    .reactionType("LIKE")
                    .build());
        } catch (Exception e) {
            log.debug("[REACT] comment realtime broadcast skipped: {}", e.getMessage());
        }
    }

}
