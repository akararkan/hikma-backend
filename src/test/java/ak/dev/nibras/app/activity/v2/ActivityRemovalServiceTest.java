package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.ActivityLookupEntity;
import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.cassandra.repository.ActivityLookupRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityByTypeRepository;
import ak.dev.nibras.app.activity.cassandra.repository.UserActivityCassandraRepository;
import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByUserRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** DELETE /{category}/{id}: 404 for unknown or someone else's, 204 for removed or already removed. */
class ActivityRemovalServiceTest {

    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();
    final ActivityViewStateRepository states = mock(ActivityViewStateRepository.class);
    final ActivityViewByUserRepository times = mock(ActivityViewByUserRepository.class);
    final CassandraReactionService reactions = mock(CassandraReactionService.class);
    final ActivityLikesPageRepository likePages = mock(ActivityLikesPageRepository.class);
    final ReactionByUserRepository reactionsByUser = mock(ReactionByUserRepository.class);
    final CommentLookupRepository commentLookups = mock(CommentLookupRepository.class);
    final CassandraCommentService commentService = mock(CassandraCommentService.class);
    final ActivityLookupRepository activityLookups = mock(ActivityLookupRepository.class);
    final ActivityTypePageRepository typePages = mock(ActivityTypePageRepository.class);
    final UserActivityCassandraRepository activityRows = mock(UserActivityCassandraRepository.class);
    final UserActivityByTypeRepository activityTypeRows = mock(UserActivityByTypeRepository.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    final ActivityRemovalService svc = new ActivityRemovalService(states, times, reactions, likePages, reactionsByUser,
            commentLookups, commentService, activityLookups, typePages, activityRows, activityTypeRows, redis);

    // ── views ────────────────────────────────────────────────────────────

    @Test void removingAViewDeletesBothRowsAndDropsTheCountCache() {
        UUID reel = UUID.randomUUID();
        Instant last = Instant.parse("2026-12-24T07:00:00Z");
        when(states.find(me, "reel", reel)).thenReturn(Optional.of(ActivityViewStateEntity.builder()
                .userId(me).contentType("reel").contentId(reel).lastViewedAt(last).build()));
        svc.remove(me, ActivityCategory.REELS, reel.toString());
        verify(times).deleteRow(me, last, "reel", reel);
        verify(states).deleteRow(me, "reel", reel);
        verify(redis).markRemoved(me, ActivityCategory.REELS, reel.toString());
        verify(redis).evictCounts(me);
    }

    @Test void unknownIdIs404AndAlreadyRemovedIs204() {
        UUID reel = UUID.randomUUID();
        when(states.find(any(), any(), any())).thenReturn(Optional.empty());
        assertNotFound(() -> svc.remove(me, ActivityCategory.REELS, reel.toString()));
        assertNotFound(() -> svc.remove(me, ActivityCategory.POSTS, "not-a-uuid"));

        when(redis.wasRemoved(me, ActivityCategory.REELS, reel.toString())).thenReturn(true);
        assertDoesNotThrow(() -> svc.remove(me, ActivityCategory.REELS, reel.toString()));     // 204
        verify(times, never()).deleteRow(any(), any(), any(), any());
        verify(redis, never()).evictCounts(any());
    }

    // ── likes ────────────────────────────────────────────────────────────

    @Test void likeRemovalGoesThroughTheIdempotentUnlike() {
        UUID post = UUID.randomUUID();
        when(reactions.hasUserReacted(post, me)).thenReturn(true);
        svc.remove(me, ActivityCategory.LIKES, post.toString());
        verify(reactions).removePostReaction(post, me);
        verify(reactions, never()).togglePostReaction(any(), any());
        verify(reactions, never()).addPostReaction(any(), any());
        verify(redis).evictCounts(me);
    }

    @Test void likeOfADeletedPostRemovesTheLeftoverRowOnly() {
        UUID post = UUID.randomUUID();
        Instant at = Instant.parse("2026-12-01T00:00:00Z");
        when(reactions.hasUserReacted(post, me)).thenReturn(false);
        when(likePages.newest(me, ActivityRemovalService.ORPHAN_LIKE_SCAN))
                .thenReturn(List.of(new ReactionByUserEntity(me, at.plusSeconds(9), UUID.randomUUID()),
                                    new ReactionByUserEntity(me, at, post)));
        svc.remove(me, ActivityCategory.LIKES, post.toString());
        verify(reactionsByUser).delete(me, at, post);
        verify(reactions, never()).removePostReaction(any(), any());
    }

    @Test void likeTheUserNeverMadeIs404() {
        UUID someoneElsesLike = UUID.randomUUID();
        when(reactions.hasUserReacted(someoneElsesLike, me)).thenReturn(false);
        when(likePages.newest(eq(me), anyInt())).thenReturn(List.of());
        assertNotFound(() -> svc.remove(me, ActivityCategory.LIKES, someoneElsesLike.toString()));
        verify(reactions, never()).removePostReaction(any(), any());
    }

    // ── comments ─────────────────────────────────────────────────────────

    @Test void commentRemovalReusesTheOwnerCheckedDelete() {
        UUID c = UUID.randomUUID();
        when(commentLookups.findById(c)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c).authorId(me).build()));
        svc.remove(me, ActivityCategory.COMMENTS, c.toString());
        verify(commentService).deleteComment(c, me);
        verify(redis).evictCounts(me);
    }

    @Test void someoneElsesCommentIs404NotForbiddenAndIsNotDeleted() {
        UUID c = UUID.randomUUID();
        when(commentLookups.findById(c)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c).authorId(other).build()));
        assertNotFound(() -> svc.remove(me, ActivityCategory.COMMENTS, c.toString()));
        verify(commentService, never()).deleteComment(any(), any());
    }

    @Test void commentWhosePostIsDeletedCountsAsAlreadyGone() {
        UUID c = UUID.randomUUID();
        when(commentLookups.findById(c)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c).authorId(me).build()));
        doThrow(new ResourceNotFoundException("Post", "id", UUID.randomUUID())).when(commentService).deleteComment(c, me);
        assertDoesNotThrow(() -> svc.remove(me, ActivityCategory.COMMENTS, c.toString()));
    }

    // ── searches ─────────────────────────────────────────────────────────

    @Test void searchRemovalDeletesEveryRowWithTheSameNormalisedTermInAllThreeTables() {
        UUID newest = UUID.randomUUID(), older = UUID.randomUUID(), hashtag = UUID.randomUUID(), unrelated = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-24T07:00:00Z");
        when(activityLookups.findById(newest)).thenReturn(Optional.of(
                new ActivityLookupEntity(newest, me, "GLOBAL_SEARCH", t)));
        when(typePages.findRow(me, "GLOBAL_SEARCH", t, newest)).thenReturn(Optional.of(row("GLOBAL_SEARCH", t, newest, "#Gaza ")));
        when(typePages.newest(eq(me), eq("GLOBAL_SEARCH"), anyInt())).thenReturn(List.of(
                row("GLOBAL_SEARCH", t, newest, "#Gaza "), row("GLOBAL_SEARCH", t.minusSeconds(5), unrelated, "olive"),
                row("GLOBAL_SEARCH", t.minusSeconds(9), older, "#gaza")));
        when(typePages.newest(eq(me), eq("HASHTAG_SEARCH"), anyInt())).thenReturn(List.of(
                row("HASHTAG_SEARCH", t.minusSeconds(3), hashtag, "#GAZA")));

        svc.remove(me, ActivityCategory.SEARCHES, newest.toString());
        for (UUID id : List.of(newest, older, hashtag)) {
            verify(activityRows).delete(eq(me), any(), eq(id));
            verify(activityLookups).deleteById(id);
        }
        verify(activityTypeRows).delete(me, "HASHTAG_SEARCH", t.minusSeconds(3), hashtag);
        verify(activityRows, never()).delete(any(), any(), eq(unrelated));
        verify(redis).evictCounts(me);
    }

    @Test void searchIdOfAnotherUserOrAnotherTypeIs404() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        when(activityLookups.findById(a)).thenReturn(Optional.of(new ActivityLookupEntity(a, other, "GLOBAL_SEARCH", Instant.now())));
        when(activityLookups.findById(b)).thenReturn(Optional.of(new ActivityLookupEntity(b, me, "POST_REACTION", Instant.now())));
        assertNotFound(() -> svc.remove(me, ActivityCategory.SEARCHES, a.toString()));
        assertNotFound(() -> svc.remove(me, ActivityCategory.SEARCHES, b.toString()));
        verifyNoInteractions(activityRows, activityTypeRows);
    }

    private UserActivityByTypeEntity row(String type, Instant at, UUID id, String q) {
        return UserActivityByTypeEntity.builder().userId(me).activityType(type).createdAt(at).activityId(id).query(q).build();
    }

    private static void assertNotFound(Executable e) {
        AppException ex = assertThrows(AppException.class, e);
        assertEquals(404, ex.getStatus().value());
        assertEquals("NOT_FOUND", ex.getErrorCode());
    }
}
