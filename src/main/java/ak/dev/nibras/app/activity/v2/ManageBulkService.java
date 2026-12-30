package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.ActivityLikesPageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentReactionEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentReactionRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByUserRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * The bulk actions of the manage tabs (docs/activity-manage/PHASE1_BACKEND.md): delete posts, restore posts, delete comments,
 * remove likes, restore likes. At most {@value #MAX_IDS} ids per request.
 *
 * <p><b>No second copy of the rules.</b> This class contains no ownership or moderation rule of its own. Every id goes, one at a time,
 * through the service the single-item route uses ({@code CassandraPostService.deletePost} / {@code restorePost} with
 * {@code ContentAccessPolicy}, {@code CassandraStoryService.deleteStory}, {@code CassandraCommentService.deleteComment},
 * {@code CassandraReactionService}), with the caller as the actor. An id that is not the caller's, unknown, already gone, or locked
 * by moderation makes that service refuse; the refusal is counted as {@code skipped}. It is never an error for the request and it
 * never touches anything. The per-item rate-limit buckets (30 a minute) live in {@code PostActionsService}, not in these services,
 * so a bulk call of 100 does not trip them; the whole call is limited by one {@code activity-bulk} bucket in the controller.</p>
 *
 * <p>Logs carry the action name and two counts. Never an id, a caption or a comment.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ManageBulkService {

    public static final int MAX_IDS = 100;
    /** How far back the orphan-like scan reaches when a like's time is not known. */
    static final int ORPHAN_LIKE_SCAN = ActivityRemovalService.ORPHAN_LIKE_SCAN;

    private final CassandraPostService            posts;
    private final CassandraStoryService           storyService;
    private final CassandraCommentService         commentService;
    private final CassandraReactionService        reactions;
    private final CommentLookupRepository         commentLookups;
    private final CommentByPostRepository         comments;
    private final ReplyByCommentRepository        replies;
    private final CommentByAuthorRepository       commentIndex;
    private final ReactionByPostRepository        postLikeRows;
    private final ReactionByUserRepository        postLikeIndex;
    private final ActivityLikesPageRepository     likePages;
    private final CommentReactionRepository       commentLikeRows;
    private final CommentReactionByUserRepository commentLikeIndex;
    private final StoryLookupRepository           storyLookups;
    private final ActivityContentResolver         resolver;
    private final ActivityRedisState              redisState;

    // ══════════════════════════════════════════════════════════════════════
    //  posts
    // ══════════════════════════════════════════════════════════════════════

    /** Soft-deletes posts and reels (restorable) and deletes stories (final). */
    public ManageDtos.BulkResult deletePosts(UUID me, List<String> rawIds) {
        List<UUID> ids = parseIds(rawIds);
        List<String> done = new ArrayList<>(), restorable = new ArrayList<>();
        int skipped = 0;
        for (UUID id : ids) {
            try {
                CassandraPostService.DeleteOutcome o;
                try {
                    o = posts.deletePost(id, me);                              // ContentAccessPolicy.requireDelete + moderation lock inside
                } catch (ResourceNotFoundException notAPost) {
                    if (storyLookups.findById(id).isEmpty()) { skipped++; continue; }
                    storyService.deleteStory(id, me);                          // owner check inside (story_lookup author)
                    done.add(id.toString());
                    continue;
                }
                if (o == CassandraPostService.DeleteOutcome.DELETED) { done.add(id.toString()); restorable.add(id.toString()); }
                else skipped++;                                                // already deleted: nothing was done now
            } catch (RuntimeException e) {
                skipped++;
                refused("posts.delete", e);
            }
        }
        return finish("posts.delete", me, new ManageDtos.BulkResult(done.size(), skipped, done, restorable));
    }

    /** The Undo of a post delete: each post comes back where it was (stories cannot come back and are skipped). */
    public ManageDtos.BulkResult restorePosts(UUID me, List<String> rawIds) {
        List<UUID> ids = parseIds(rawIds);
        List<String> done = new ArrayList<>();
        int skipped = 0;
        for (UUID id : ids) {
            try {
                posts.restorePost(id, me);                                     // ContentAccessPolicy.requireRestore inside; 404 after a purge
                done.add(id.toString());
            } catch (RuntimeException e) {
                skipped++;
                refused("posts.restore", e);
            }
        }
        return finish("posts.restore", me, new ManageDtos.BulkResult(done.size(), skipped, done, null));
    }

    // ══════════════════════════════════════════════════════════════════════
    //  comments
    // ══════════════════════════════════════════════════════════════════════

    /**
     * Deletes comments and replies (final: a comment cannot be restored, the clients hold the request for the Undo window).
     * Replies are processed before top-level comments so that deleting a comment together with its own replies lowers the counters
     * once for each, not twice.
     */
    public ManageDtos.BulkResult deleteComments(UUID me, List<String> rawIds) {
        List<UUID> ids = parseIds(rawIds);
        Map<UUID, CommentLookupEntity> lookups = new HashMap<>();
        for (CommentLookupEntity l : commentLookups.findAllById(ids)) lookups.put(l.getCommentId(), l);

        List<UUID> ordered = new ArrayList<>(ids);
        ordered.sort(Comparator.comparingInt(id -> {
            CommentLookupEntity l = lookups.get(id);
            return l != null && Boolean.TRUE.equals(l.getReply()) ? 0 : 1;
        }));

        List<String> done = new ArrayList<>();
        int skipped = 0;
        for (UUID id : ordered) {
            CommentLookupEntity l = lookups.get(id);
            if (l == null || !me.equals(l.getAuthorId())) { skipped++; continue; }    // unknown, gone, or somebody else's: acts on nothing
            try {
                if (!liveRowExists(l)) {                                               // a reply its parent's delete already took with it
                    dropIndexRow(me, l);
                    skipped++;
                    continue;
                }
                try {
                    commentService.deleteComment(id, me);                              // author check, thread check, counters, realtime
                } catch (ResourceNotFoundException frozen) {
                    // Its post is deleted or purged: the thread is frozen and the comment cannot be deleted, but the row in MY list
                    // must be removable ("Remove"). Only my own index row goes; the comment itself leaves with the post's purge.
                    dropIndexRow(me, l);
                }
                done.add(id.toString());
            } catch (RuntimeException e) {
                skipped++;
                refused("comments.delete", e);
            }
        }
        return finish("comments.delete", me, new ManageDtos.BulkResult(done.size(), skipped, done, null));
    }

    private boolean liveRowExists(CommentLookupEntity l) {
        if (Boolean.TRUE.equals(l.getReply())) {
            return l.getParentId() != null && replies.findRow(l.getParentId(), l.getCreatedAt(), l.getCommentId())
                    .filter(x -> !Boolean.TRUE.equals(x.getDeleted())).isPresent();
        }
        return l.getPostId() != null && comments.findRow(l.getPostId(), l.getCreatedAt(), l.getCommentId())
                .filter(x -> !Boolean.TRUE.equals(x.getDeleted())).isPresent();
    }

    private void dropIndexRow(UUID me, CommentLookupEntity l) {
        if (l.getCreatedAt() != null) commentIndex.deleteRow(me, l.getCreatedAt(), l.getCommentId());
    }

    // ══════════════════════════════════════════════════════════════════════
    //  likes
    // ══════════════════════════════════════════════════════════════════════

    /** Removes my likes (posts, reels, comments), also when the target is no longer available. Reports the original like time. */
    public ManageDtos.LikeBulkResult removeLikes(UUID me, List<ManageDtos.LikeRef> raw) {
        List<LikeKey> keys = parseLikes(raw, false);
        List<ManageDtos.LikeDone> done = new ArrayList<>();
        int skipped = 0;
        List<ReactionByUserEntity> orphanScan = null;                              // read at most once per request
        List<CommentReactionByUserEntity> commentScan = null;
        for (LikeKey k : keys) {
            try {
                if (k.comment()) {
                    Optional<CommentReactionEntity> prior = commentLikeRows.find(k.id(), me);
                    if (prior.isPresent()) {
                        UUID postId = commentLookups.findById(k.id()).map(CommentLookupEntity::getPostId).orElse(null);
                        reactions.removeCommentReaction(k.id(), postId, me);       // LWT-guarded, lowers the count once, removes my index row
                        done.add(new ManageDtos.LikeDone(k.id().toString(), "comment", ActivityHttp.iso(prior.get().getCreatedAt())));
                        continue;
                    }
                    Instant at = k.likedAt();                                      // the comment is gone: only my index row can be left
                    if (at == null || commentLikeIndex.findRow(me, at, k.id()).isEmpty()) {
                        if (commentScan == null) commentScan = commentLikeIndex.newest(me, ORPHAN_LIKE_SCAN);
                        at = null;
                        for (CommentReactionByUserEntity r : commentScan) if (k.id().equals(r.getCommentId())) { at = r.getCreatedAt(); break; }
                    }
                    if (at == null) { skipped++; continue; }
                    commentLikeIndex.deleteRow(me, at, k.id());
                    done.add(new ManageDtos.LikeDone(k.id().toString(), "comment", ActivityHttp.iso(at)));
                } else {
                    Optional<ReactionByPostEntity> prior = postLikeRows.find(k.id(), me);
                    if (prior.isPresent()) {
                        reactions.removePostReaction(k.id(), me);                  // LWT-guarded, lowers the count once, sends no notification
                        done.add(new ManageDtos.LikeDone(k.id().toString(), "post", ActivityHttp.iso(prior.get().getCreatedAt())));
                        continue;
                    }
                    // The post was purged: its like rows are gone, the row in MY history stays. Remove just that one.
                    Instant at = k.likedAt();
                    if (at == null || likePages.findRow(me, at, k.id()).isEmpty()) {
                        if (orphanScan == null) orphanScan = likePages.newest(me, ORPHAN_LIKE_SCAN);
                        at = null;
                        for (ReactionByUserEntity r : orphanScan) if (k.id().equals(r.getPostId())) { at = r.getCreatedAt(); break; }
                    }
                    if (at == null) { skipped++; continue; }
                    postLikeIndex.delete(me, at, k.id());
                    done.add(new ManageDtos.LikeDone(k.id().toString(), "post", ActivityHttp.iso(at)));
                }
            } catch (RuntimeException e) {
                skipped++;
                refused("likes.remove", e);
            }
        }
        ManageDtos.LikeBulkResult r = new ManageDtos.LikeBulkResult(done.size(), skipped, done);
        finish("likes.remove", me, r.done(), r.skipped());
        return r;
    }

    /** The Undo of a like removal: each like comes back with its original time; refused (skipped) when the target is not available now. */
    public ManageDtos.LikeBulkResult restoreLikes(UUID me, List<ManageDtos.LikeRef> raw) {
        List<LikeKey> keys = parseLikes(raw, true);
        Map<UUID, CommentLookupEntity> lookups = new HashMap<>();
        List<UUID> commentIds = keys.stream().filter(LikeKey::comment).map(LikeKey::id).toList();
        if (!commentIds.isEmpty()) for (CommentLookupEntity l : commentLookups.findAllById(commentIds)) lookups.put(l.getCommentId(), l);
        Set<UUID> postIds = new LinkedHashSet<>();
        for (LikeKey k : keys) {
            if (!k.comment()) postIds.add(k.id());
            else { CommentLookupEntity l = lookups.get(k.id()); if (l != null && l.getPostId() != null) postIds.add(l.getPostId()); }
        }
        Set<UUID> available = resolver.availableIds(me, postIds);                  // servable, not blocked, author active

        int done = 0, skipped = 0;
        for (LikeKey k : keys) {
            try {
                boolean ok;
                if (k.comment()) {
                    CommentLookupEntity l = lookups.get(k.id());
                    if (l == null || l.getPostId() == null || !available.contains(l.getPostId())) { skipped++; continue; }
                    ok = reactions.restoreCommentReaction(k.id(), l.getPostId(), me, k.likedAt());
                } else {
                    if (!available.contains(k.id())) { skipped++; continue; }
                    ok = reactions.restorePostReaction(k.id(), me, k.likedAt());
                }
                if (ok) done++; else skipped++;                                    // already liked: nothing was restored
            } catch (RuntimeException e) {
                skipped++;
                refused("likes.restore", e);
            }
        }
        ManageDtos.LikeBulkResult r = new ManageDtos.LikeBulkResult(done, skipped, null);
        finish("likes.restore", me, done, skipped);
        return r;
    }

    // ══════════════════════════════════════════════════════════════════════
    //  validation and bookkeeping
    // ══════════════════════════════════════════════════════════════════════

    record LikeKey(UUID id, boolean comment, Instant likedAt) {}

    /** 1 to {@value #MAX_IDS} ids, all UUIDs, repeats removed (first wins). The whole request is refused when the shape is wrong. */
    static List<UUID> parseIds(List<String> raw) {
        if (raw == null || raw.isEmpty()) throw ActivityErrors.invalidId("ids is required.");
        if (raw.size() > MAX_IDS) throw ActivityErrors.tooManyIds(MAX_IDS);
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        for (String s : raw) out.add(uuid(s));
        return new ArrayList<>(out);
    }

    static List<LikeKey> parseLikes(List<ManageDtos.LikeRef> raw, boolean likedAtRequired) {
        if (raw == null || raw.isEmpty()) throw ActivityErrors.invalidId("items is required.");
        if (raw.size() > MAX_IDS) throw ActivityErrors.tooManyIds(MAX_IDS);
        LinkedHashMap<String, LikeKey> out = new LinkedHashMap<>();
        for (ManageDtos.LikeRef r : raw) {
            if (r == null) throw ActivityErrors.invalidId("An item is not valid.");
            UUID id = uuid(r.id());
            String kind = r.kind() == null ? "" : r.kind().trim().toLowerCase(Locale.ROOT);
            if (!kind.equals("post") && !kind.equals("reel") && !kind.equals("comment")) throw ActivityErrors.invalidId("An item kind is not valid.");
            boolean comment = kind.equals("comment");
            Instant at = null;
            if (r.likedAt() != null && !r.likedAt().isBlank()) at = ActivityQueryService.parseInstant(r.likedAt(), "likedAt", false);
            else if (likedAtRequired) throw ActivityErrors.invalidId("likedAt is required.");
            out.putIfAbsent((comment ? "c:" : "p:") + id, new LikeKey(id, comment, at));
        }
        return new ArrayList<>(out.values());
    }

    private static UUID uuid(String s) {
        if (s == null || s.isBlank()) throw ActivityErrors.invalidId("An id is not valid.");
        try {
            return UUID.fromString(s.trim());
        } catch (IllegalArgumentException e) {
            throw ActivityErrors.invalidId("An id is not valid.");
        }
    }

    private ManageDtos.BulkResult finish(String action, UUID me, ManageDtos.BulkResult r) {
        finish(action, me, r.done(), r.skipped());
        return r;
    }

    /** Counts and the action name, nothing else; and the tab counts of this person are recomputed on the next read. */
    private void finish(String action, UUID me, int done, int skipped) {
        redisState.evictManageCounts(me);
        redisState.evictCounts(me);
        log.info("[ACTIVITY-MANAGE] {} done={} skipped={}", action, done, skipped);
    }

    /** A refused id: the exception class only (never its message, which can name an id or a caption). */
    private static void refused(String action, RuntimeException e) {
        if (e instanceof ak.dev.nibras.app.common.exception.AppException || e instanceof ResourceNotFoundException
                || e instanceof SecurityException) {
            log.debug("[ACTIVITY-MANAGE] {} refused one item ({})", action, e.getClass().getSimpleName());
        } else {
            log.warn("[ACTIVITY-MANAGE] {} failed on one item ({})", action, e.getClass().getSimpleName());
        }
    }
}
