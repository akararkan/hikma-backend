package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.entity.*;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Bulk comment delete and like remove / restore (AC7, AC8, E5, E8): ownership per id, order, original like time, no notification path. */
class ManageBulkServiceTest {

    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();
    final CassandraPostService posts = mock(CassandraPostService.class);
    final CassandraStoryService stories = mock(CassandraStoryService.class);
    final CassandraCommentService commentService = mock(CassandraCommentService.class);
    final CassandraReactionService reactions = mock(CassandraReactionService.class);
    final CommentLookupRepository lookups = mock(CommentLookupRepository.class);
    final CommentByPostRepository comments = mock(CommentByPostRepository.class);
    final ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
    final CommentByAuthorRepository commentIndex = mock(CommentByAuthorRepository.class);
    final ReactionByPostRepository postLikeRows = mock(ReactionByPostRepository.class);
    final ReactionByUserRepository postLikeIndex = mock(ReactionByUserRepository.class);
    final ActivityLikesPageRepository likePages = mock(ActivityLikesPageRepository.class);
    final CommentReactionRepository commentLikeRows = mock(CommentReactionRepository.class);
    final CommentReactionByUserRepository commentLikeIndex = mock(CommentReactionByUserRepository.class);
    final StoryLookupRepository storyLookups = mock(StoryLookupRepository.class);
    final ActivityContentResolver resolver = mock(ActivityContentResolver.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    ManageBulkService bulk;
    static final Instant T = Instant.parse("2026-12-20T10:00:00.123Z");

    @BeforeEach void wire() {
        bulk = new ManageBulkService(posts, stories, commentService, reactions, lookups, comments, replies, commentIndex, postLikeRows,
                postLikeIndex, likePages, commentLikeRows, commentLikeIndex, storyLookups, resolver, redis);
    }

    private static List<String> s(UUID... ids) { List<String> l = new ArrayList<>(); for (UUID i : ids) l.add(i.toString()); return l; }

    CommentLookupEntity lookup(UUID id, UUID author, UUID post, UUID parent, boolean reply) {
        return CommentLookupEntity.builder().commentId(id).authorId(author).postId(post).parentId(parent).reply(reply).createdAt(T).build();
    }

    // ── comments ─────────────────────────────────────────────────────────────

    @Test void onlyMyCommentsAreDeletedForeignAndUnknownOnesAreSkipped() {
        UUID mine = UUID.randomUUID(), theirs = UUID.randomUUID(), unknown = UUID.randomUUID(), post = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(mine, me, post, null, false), lookup(theirs, other, post, null, false)));
        when(comments.findRow(post, T, mine)).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(mine).build()));
        ManageDtos.BulkResult r = bulk.deleteComments(me, s(mine, theirs, unknown));
        assertEquals(1, r.done());
        assertEquals(2, r.skipped());
        assertEquals(List.of(mine.toString()), r.doneIds());
        verify(commentService).deleteComment(mine, me);
        verify(commentService, never()).deleteComment(eq(theirs), any());
        verify(commentService, never()).deleteComment(eq(unknown), any());
        verify(redis).evictManageCounts(me);
    }

    @Test void repliesGoBeforeTheirParentSoTheCountersMoveOnceEach() {
        UUID parent = UUID.randomUUID(), reply = UUID.randomUUID(), post = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(parent, me, post, null, false), lookup(reply, me, post, parent, true)));
        when(comments.findRow(post, T, parent)).thenReturn(Optional.of(CommentByPostEntity.builder().build()));
        when(replies.findRow(parent, T, reply)).thenReturn(Optional.of(ReplyByCommentEntity.builder().build()));
        ManageDtos.BulkResult r = bulk.deleteComments(me, s(parent, reply));      // the person selected the parent first
        assertEquals(2, r.done());
        InOrder order = inOrder(commentService);
        order.verify(commentService).deleteComment(reply, me);
        order.verify(commentService).deleteComment(parent, me);
    }

    @Test void aReplyThatItsParentsDeleteAlreadyTookIsSkippedAndItsIndexRowCleaned() {
        UUID parent = UUID.randomUUID(), reply = UUID.randomUUID(), post = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(reply, me, post, parent, true)));
        when(replies.findRow(parent, T, reply)).thenReturn(Optional.empty());
        ManageDtos.BulkResult r = bulk.deleteComments(me, s(reply));
        assertEquals(0, r.done());
        assertEquals(1, r.skipped());
        verify(commentService, never()).deleteComment(any(), any());              // no second counter decrement
        verify(commentIndex).deleteRow(me, T, reply);
    }

    @Test void underADeletedPostOnlyMyOwnListRowGoesAndTheCommentIsLeftToThePurge() {
        UUID c = UUID.randomUUID(), post = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(c, me, post, null, false)));
        when(comments.findRow(post, T, c)).thenReturn(Optional.of(CommentByPostEntity.builder().build()));
        doThrow(new ResourceNotFoundException("Post", "id", post)).when(commentService).deleteComment(c, me);
        ManageDtos.BulkResult r = bulk.deleteComments(me, s(c));
        assertEquals(1, r.done());
        verify(commentIndex).deleteRow(me, T, c);
    }

    @Test void aRefusalOfTheServiceIsSkippedAndNeverFailsTheRequest() {
        UUID c = UUID.randomUUID(), c2 = UUID.randomUUID(), post = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(c, me, post, null, false), lookup(c2, me, post, null, false)));
        when(comments.findRow(any(), any(), any())).thenReturn(Optional.of(CommentByPostEntity.builder().build()));
        doThrow(new ForbiddenException("locked", "POST_LOCKED_BY_MODERATION")).when(commentService).deleteComment(c, me);
        ManageDtos.BulkResult r = bulk.deleteComments(me, s(c, c2));
        assertEquals(1, r.done());
        assertEquals(1, r.skipped());
        assertEquals(List.of(c2.toString()), r.doneIds());
    }

    // ── likes: remove ────────────────────────────────────────────────────────

    @Test void removeAnswersWithTheOriginalLikeTimeOfEachItem() {
        UUID post = UUID.randomUUID(), comment = UUID.randomUUID(), commentPost = UUID.randomUUID();
        Instant postAt = Instant.parse("2026-12-10T08:00:00.456Z"), commentAt = Instant.parse("2026-12-11T09:00:00.789Z");
        when(postLikeRows.find(post, me)).thenReturn(Optional.of(ReactionByPostEntity.builder().postId(post).userId(me).createdAt(postAt).build()));
        when(commentLikeRows.find(comment, me)).thenReturn(Optional.of(CommentReactionEntity.builder().commentId(comment).userId(me).createdAt(commentAt).build()));
        when(lookups.findById(comment)).thenReturn(Optional.of(lookup(comment, other, commentPost, null, false)));
        ManageDtos.LikeBulkResult r = bulk.removeLikes(me, List.of(new ManageDtos.LikeRef(post.toString(), "reel", null),
                new ManageDtos.LikeRef(comment.toString(), "comment", null)));
        assertEquals(2, r.done());
        assertEquals(0, r.skipped());
        assertEquals("2026-12-10T08:00:00.456Z", r.doneItems().get(0).likedAt());
        assertEquals("post", r.doneItems().get(0).kind());
        assertEquals("2026-12-11T09:00:00.789Z", r.doneItems().get(1).likedAt());
        assertEquals("comment", r.doneItems().get(1).kind());
        verify(reactions).removePostReaction(post, me);                          // the existing unlike: LWT, one decrement, no notification
        verify(reactions).removeCommentReaction(comment, commentPost, me);
        verifyNoMoreInteractions(reactions);                                      // in particular: nothing that likes, nothing that notifies
    }

    @Test void aLikeOfAPurgedPostIsRemovedByItsKnownTimeOrThroughOneSharedScan() {
        UUID p1 = UUID.randomUUID(), p2 = UUID.randomUUID(), p3 = UUID.randomUUID(), absent = UUID.randomUUID();
        Instant a1 = Instant.parse("2026-12-01T00:00:00Z"), a3 = Instant.parse("2026-12-03T00:00:00Z");
        when(postLikeRows.find(any(), eq(me))).thenReturn(Optional.empty());
        when(likePages.findRow(me, a1, p1)).thenReturn(Optional.of(ReactionByUserEntity.builder().build()));   // the client knew the time
        when(likePages.newest(eq(me), anyInt())).thenReturn(List.of(
                ReactionByUserEntity.builder().userId(me).createdAt(a3).postId(p3).build(),
                ReactionByUserEntity.builder().userId(me).createdAt(Instant.parse("2026-12-02T00:00:00Z")).postId(p2).build()));
        ManageDtos.LikeBulkResult r = bulk.removeLikes(me, List.of(
                new ManageDtos.LikeRef(p1.toString(), "post", "2026-12-01T00:00:00Z"),
                new ManageDtos.LikeRef(p2.toString(), "post", null),
                new ManageDtos.LikeRef(p3.toString(), "post", null),
                new ManageDtos.LikeRef(absent.toString(), "post", null)));
        assertEquals(3, r.done());
        assertEquals(1, r.skipped());
        verify(postLikeIndex).delete(me, a1, p1);
        verify(postLikeIndex).delete(me, Instant.parse("2026-12-02T00:00:00Z"), p2);
        verify(postLikeIndex).delete(me, a3, p3);
        verify(likePages, times(1)).newest(eq(me), anyInt());                     // scanned once for the whole request
        verify(reactions, never()).removePostReaction(any(), any());
    }

    @Test void likeRemovalIsAlwaysKeyedByTheCallerNeverByAnotherUser() {
        UUID post = UUID.randomUUID();
        when(postLikeRows.find(post, me)).thenReturn(Optional.empty());
        when(postLikeRows.find(post, other)).thenReturn(Optional.of(ReactionByPostEntity.builder().postId(post).userId(other).createdAt(T).build()));
        ManageDtos.LikeBulkResult r = bulk.removeLikes(me, List.of(new ManageDtos.LikeRef(post.toString(), "post", null)));
        assertEquals(0, r.done());
        assertEquals(1, r.skipped());
        verify(reactions, never()).removePostReaction(any(), eq(other));
        verify(reactions, never()).removePostReaction(any(), any());
    }

    @Test void badLikeItemsRefuseTheWholeRequest() {
        String id = UUID.randomUUID().toString();
        for (List<ManageDtos.LikeRef> bad : List.of(
                List.of(new ManageDtos.LikeRef(id, "story", null)), List.of(new ManageDtos.LikeRef(id, null, null)),
                List.of(new ManageDtos.LikeRef("x", "post", null)), List.of(new ManageDtos.LikeRef(id, "post", "yesterday")),
                List.<ManageDtos.LikeRef>of())) {
            AppException e = assertThrows(AppException.class, () -> bulk.removeLikes(me, bad));
            assertTrue(Set.of("INVALID_ID", "INVALID_RANGE").contains(e.getErrorCode()), e.getErrorCode());
            assertEquals(400, e.getStatus().value());
        }
        List<ManageDtos.LikeRef> many = new ArrayList<>();
        for (int i = 0; i < 101; i++) many.add(new ManageDtos.LikeRef(UUID.randomUUID().toString(), "post", null));
        assertEquals("TOO_MANY_IDS", assertThrows(AppException.class, () -> bulk.removeLikes(me, many)).getErrorCode());
        assertEquals("TOO_MANY_IDS", assertThrows(AppException.class, () -> bulk.restoreLikes(me, many)).getErrorCode());
        verifyNoInteractions(reactions);
    }

    // ── likes: restore (Undo) ────────────────────────────────────────────────

    @Test void restoreBringsTheLikeBackWithItsOriginalTimeAndSkipsUnavailableTargets() {
        UUID post = UUID.randomUUID(), gone = UUID.randomUUID(), comment = UUID.randomUUID(), cPost = UUID.randomUUID(), already = UUID.randomUUID();
        Instant at = Instant.parse("2026-12-10T08:00:00.456Z");
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(comment, other, cPost, null, false)));
        when(resolver.availableIds(eq(me), any())).thenReturn(Set.of(post, cPost, already));
        when(reactions.restorePostReaction(post, me, at)).thenReturn(true);
        when(reactions.restorePostReaction(already, me, at)).thenReturn(false);
        when(reactions.restoreCommentReaction(comment, cPost, me, at)).thenReturn(true);
        ManageDtos.LikeBulkResult r = bulk.restoreLikes(me, List.of(
                new ManageDtos.LikeRef(post.toString(), "post", at.toString()),
                new ManageDtos.LikeRef(gone.toString(), "reel", at.toString()),
                new ManageDtos.LikeRef(comment.toString(), "comment", at.toString()),
                new ManageDtos.LikeRef(already.toString(), "post", at.toString())));
        assertEquals(2, r.done());
        assertEquals(2, r.skipped());
        assertNull(r.doneItems());
        verify(reactions).restorePostReaction(post, me, at);                      // the ORIGINAL time
        verify(reactions).restoreCommentReaction(comment, cPost, me, at);
        verify(reactions, never()).restorePostReaction(eq(gone), any(), any());
        verify(reactions, never()).addPostReaction(any(), any());                  // never the normal like path (it notifies)
        verify(reactions, never()).toggleCommentReaction(any(), any(), any());
    }

    @Test void restoreNeedsTheOriginalTime() {
        AppException e = assertThrows(AppException.class,
                () -> bulk.restoreLikes(me, List.of(new ManageDtos.LikeRef(UUID.randomUUID().toString(), "post", null))));
        assertEquals("INVALID_ID", e.getErrorCode());
        verifyNoInteractions(reactions);
    }

    @Test void aCommentOfAnUnavailablePostCannotBeRestored() {
        UUID comment = UUID.randomUUID(), cPost = UUID.randomUUID();
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(comment, other, cPost, null, false)));
        when(resolver.availableIds(eq(me), any())).thenReturn(Set.of());
        ManageDtos.LikeBulkResult r = bulk.restoreLikes(me, List.of(new ManageDtos.LikeRef(comment.toString(), "comment", T.toString())));
        assertEquals(0, r.done());
        assertEquals(1, r.skipped());
        verify(reactions, never()).restoreCommentReaction(any(), any(), any(), any());
    }
}
