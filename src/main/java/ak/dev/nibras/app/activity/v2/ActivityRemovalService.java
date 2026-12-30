package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.ActivityLookupEntity;
import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ActivityLookupRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityByTypeRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityCassandraRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityLikesPageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityTypePageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateRepository;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByUserRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * {@code DELETE /{category}/{id}} (docs/activity/ACTIVITY_API.md). The owner is always the caller.
 *
 * <ul>
 *   <li>Another user's row and an unknown id are both 404 ({@code NOT_FOUND}), never 403.</li>
 *   <li>Removing something already removed is 204: a removal leaves a 7-day marker, so a repeat (a double tap, a
 *       retried request, a second tab) is recognised even though the rows themselves are gone.</li>
 *   <li>Every removal drops the hub count cache.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityRemovalService {

    /** How far back the orphan-like scan reaches (a like whose post was deleted keeps its per-user row). */
    static final int ORPHAN_LIKE_SCAN = 5_000;

    private final ActivityViewStateRepository   viewStates;
    private final ActivityViewByUserRepository  viewTimes;
    private final CassandraReactionService      reactions;
    private final ActivityLikesPageRepository   likePages;
    private final ReactionByUserRepository      reactionsByUser;
    private final CommentLookupRepository       commentLookups;
    private final CassandraCommentService       commentService;
    private final ActivityLookupRepository      activityLookups;
    private final ActivityTypePageRepository    typePages;
    private final UserActivityCassandraRepository activityRows;
    private final UserActivityByTypeRepository  activityTypeRows;
    private final ActivityRedisState            redisState;

    /** @throws ak.dev.nibras.app.common.exception.AppException {@code NOT_FOUND} for an unknown or foreign id. */
    public void remove(UUID userId, ActivityCategory c, String rawId) {
        UUID id = parse(rawId);
        boolean removed = switch (c) {
            case REELS, POSTS -> removeView(userId, c.viewContentType(), id);
            case LIKES -> removeLike(userId, id);
            case COMMENTS -> removeComment(userId, id);
            case SEARCHES -> removeSearch(userId, id);
            case MY_POSTS, MY_COMMENTS, MY_LIKES -> throw ActivityErrors.notFound();   // the manage tabs have their own endpoints
        };
        if (removed) {
            redisState.markRemoved(userId, c, id.toString());
            redisState.evictCounts(userId);
            log.info("[ACTIVITY] removed {} {} for {}", c.key(), id, userId);
            return;
        }
        if (redisState.wasRemoved(userId, c, id.toString())) return;     // already gone: 204
        throw ActivityErrors.notFound();
    }

    private static UUID parse(String raw) {
        try {
            return UUID.fromString(raw == null ? "" : raw.trim());
        } catch (IllegalArgumentException e) {
            throw ActivityErrors.notFound();
        }
    }

    // ── reels / posts: the view row (state and time rows) ────────────────

    boolean removeView(UUID userId, String type, UUID contentId) {
        ActivityViewStateEntity s = viewStates.find(userId, type, contentId).orElse(null);
        if (s == null) return false;
        if (s.getLastViewedAt() != null) viewTimes.deleteRow(userId, s.getLastViewedAt(), type, contentId);
        viewStates.deleteRow(userId, type, contentId);
        return true;
    }

    // ── likes: the existing idempotent unlike (no notification) ──────────

    boolean removeLike(UUID userId, UUID postId) {
        if (reactions.hasUserReacted(postId, userId)) {
            // CassandraReactionService.removePostReaction: LWT-guarded, lowers the count once, sends no notification.
            reactions.removePostReaction(postId, userId);
            return true;
        }
        // A like on a post that was deleted: the post's cascade wiped reactions_by_post, the user's own row stays.
        // Nothing to unlike and no counter left; remove the history row so it stops listing.
        for (ReactionByUserEntity r : likePages.newest(userId, ORPHAN_LIKE_SCAN)) {
            if (postId.equals(r.getPostId())) {
                reactionsByUser.delete(userId, r.getCreatedAt(), postId);
                return true;
            }
        }
        return false;
    }

    // ── comments: the existing owner-checked delete ──────────────────────

    boolean removeComment(UUID userId, UUID commentId) {
        CommentLookupEntity l = commentLookups.findById(commentId).orElse(null);
        if (l == null) return false;
        if (!userId.equals(l.getAuthorId())) throw ActivityErrors.notFound();    // someone else's: 404, not 403
        try {
            commentService.deleteComment(commentId, userId);   // owner check, reply rule, counters, realtime
            return true;
        } catch (ResourceNotFoundException e) {
            // The comment's post is deleted (its cascade removes the thread) or the comment just went: it is gone.
            return true;
        } catch (SecurityException e) {
            throw ActivityErrors.notFound();
        }
    }

    // ── searches: every row with the same normalised term ───────────────

    boolean removeSearch(UUID userId, UUID activityId) {
        ActivityLookupEntity l = activityLookups.findById(activityId).orElse(null);
        if (l == null) return false;
        if (!userId.equals(l.getUserId()) || !ActivityQueryService.SEARCH_TYPES.contains(l.getActivityType())) {
            throw ActivityErrors.notFound();
        }
        UserActivityByTypeEntity row = typePages.findRow(userId, l.getActivityType(), l.getCreatedAt(), activityId)
                .orElse(null);
        if (row == null) {                                     // half-written row: drop what is left
            deleteActivityRow(userId, l.getActivityType(), l.getCreatedAt(), activityId);
            return true;
        }
        String key = SearchTerms.key(row.getQuery());
        List<UserActivityByTypeEntity> same = new ArrayList<>();
        for (String t : ActivityQueryService.SEARCH_TYPES) {
            for (UserActivityByTypeEntity r : typePages.newest(userId, t, ActivityQueryService.SEARCH_WINDOW)) {
                if (r.getQuery() != null && SearchTerms.key(r.getQuery()).equals(key)) same.add(r);
            }
        }
        boolean hit = false;
        for (UserActivityByTypeEntity r : same) {
            deleteActivityRow(userId, r.getActivityType(), r.getCreatedAt(), r.getActivityId());
            hit |= activityId.equals(r.getActivityId());
        }
        if (!hit) deleteActivityRow(userId, l.getActivityType(), l.getCreatedAt(), activityId);
        log.debug("[ACTIVITY] search removal user={} rows={}", userId, Math.max(1, same.size()));
        return true;
    }

    /** The same three-table delete {@code UserActivityServiceImpl} does: both activity tables and the lookup. */
    private void deleteActivityRow(UUID userId, String type, java.time.Instant createdAt, UUID activityId) {
        activityRows.delete(userId, createdAt, activityId);
        activityTypeRows.delete(userId, type, createdAt, activityId);
        activityLookups.deleteById(activityId);
    }
}
