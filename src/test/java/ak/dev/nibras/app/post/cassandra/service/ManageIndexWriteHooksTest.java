package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorEntity;
import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository;
import ak.dev.nibras.app.common.cache.DedupGuard;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.post.cassandra.entity.*;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The write-path hooks of Your activity (docs/activity-manage/): every comment, reply and comment like writes its "mine" row, every
 * delete and unlike removes it, a failing index never fails the real write, and a service without the index (unit tests, other
 * profiles) works as before. The post-like path keeps using the existing reactions_by_user table.
 */
class ManageIndexWriteHooksTest {

    final UUID postId = UUID.randomUUID(), me = UUID.randomUUID(), other = UUID.randomUUID();
    final CommentByAuthorRepository index = mock(CommentByAuthorRepository.class);
    final CommentByPostRepository comments = mock(CommentByPostRepository.class);
    final ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
    final CommentLookupRepository lookups = mock(CommentLookupRepository.class);
    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final CommentCounterRepository counters = mock(CommentCounterRepository.class);
    final ContentModerationService moderation = mock(ContentModerationService.class);
    final DedupGuard dedup = mock(DedupGuard.class);
    CassandraCommentService svc;

    @BeforeEach void wire() {
        svc = mock(CassandraCommentService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(svc, "commentRepo", comments);
        ReflectionTestUtils.setField(svc, "replyRepo", replies);
        ReflectionTestUtils.setField(svc, "lookupRepo", lookups);
        ReflectionTestUtils.setField(svc, "postRepo", posts);
        ReflectionTestUtils.setField(svc, "commentCounterRepo", counters);
        ReflectionTestUtils.setField(svc, "contentModeration", moderation);
        ReflectionTestUtils.setField(svc, "dedupGuard", dedup);
        ReflectionTestUtils.setField(svc, "counterService", mock(CounterService.class));
        ReflectionTestUtils.setField(svc, "affinityService", mock(AuthorAffinityService.class));
        ReflectionTestUtils.setField(svc, "realtimePublisher", mock(ak.dev.nibras.app.post.realtime.PostRealtimePublisher.class));
        ReflectionTestUtils.setField(svc, "feedSignals", mock(FeedSignals.class));
        ReflectionTestUtils.setField(svc, "byAuthorRepo", index);
        // held: written, not published, so the outward half (notify, mentions) is not part of this test
        when(moderation.submitOrThrow(any())).thenReturn(new ModerationOutcome(ModerationStatus.PENDING, null, null, 0, null, "MODEL", null));
        when(dedup.isDuplicate(any(), any(), any(), any())).thenReturn(false);
        when(posts.findById(postId)).thenReturn(Optional.of(PostByIdEntity.builder().id(postId).authorId(other).status("PUBLISHED").build()));
    }

    @Test void aCommentWritesItsMineRowWithTheSameTimeAsTheThreadRow() {
        CommentByPostEntity row = svc.createComment(postId, me, "hello", null, null);
        ArgumentCaptor<CommentByAuthorEntity> c = ArgumentCaptor.forClass(CommentByAuthorEntity.class);
        verify(index).put(c.capture());
        assertEquals(me, c.getValue().getAuthorId());
        assertEquals(row.getCommentId(), c.getValue().getCommentId());
        assertEquals(row.getCreatedAt(), c.getValue().getCreatedAt());
        assertEquals(postId, c.getValue().getPostId());
        assertNull(c.getValue().getParentId());
        assertFalse(Boolean.TRUE.equals(c.getValue().getReply()));
    }

    @Test void aReplyWritesItsMineRowUnderTheTrueParent() {
        UUID parent = UUID.randomUUID(), replyTarget = UUID.randomUUID();
        when(lookups.findById(replyTarget)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(replyTarget).postId(postId)
                .parentId(parent).authorId(other).createdAt(Instant.now()).reply(true).build()));
        ReplyByCommentEntity reply = svc.replyTo(replyTarget, me, "answer", null);
        ArgumentCaptor<CommentByAuthorEntity> c = ArgumentCaptor.forClass(CommentByAuthorEntity.class);
        verify(index).put(c.capture());
        assertEquals(reply.getReplyId(), c.getValue().getCommentId());
        assertEquals(parent, c.getValue().getParentId(), "a reply to a reply sits under the thread's first comment");
        assertTrue(Boolean.TRUE.equals(c.getValue().getReply()));
    }

    @Test void deletingRemovesTheMineRowOfCommentAndReply() {
        Instant t1 = Instant.parse("2026-12-01T00:00:00Z"), t2 = Instant.parse("2026-12-02T00:00:00Z");
        UUID c1 = UUID.randomUUID(), r1 = UUID.randomUUID();
        when(lookups.findById(c1)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c1).postId(postId).authorId(me).createdAt(t1).reply(false).build()));
        when(lookups.findById(r1)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(r1).postId(postId).parentId(c1).authorId(me).createdAt(t2).reply(true).build()));
        when(counters.findByCommentId(any())).thenReturn(Optional.empty());
        svc.deleteComment(r1, me);
        svc.deleteComment(c1, me);
        verify(index).deleteRow(me, t2, r1);
        verify(index).deleteRow(me, t1, c1);
    }

    @Test void anotherUsersDeleteNeverTouchesMyIndex() {
        UUID c1 = UUID.randomUUID();
        when(lookups.findById(c1)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c1).postId(postId).authorId(me).createdAt(Instant.now()).reply(false).build()));
        assertThrows(SecurityException.class, () -> svc.deleteComment(c1, other));
        verify(index, never()).deleteRow(any(), any(), any());
    }

    @Test void aFailingIndexNeverFailsTheComment() {
        doThrow(new RuntimeException("cassandra down: secret-details")).when(index).put(any());
        CommentByPostEntity row = assertDoesNotThrow(() -> svc.createComment(postId, me, "hello", null, null));
        assertNotNull(row);
        verify(comments).save(any());
        verify(lookups).save(any());
        UUID c1 = UUID.randomUUID();
        when(lookups.findById(c1)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(c1).postId(postId).authorId(me).createdAt(Instant.now()).reply(false).build()));
        when(counters.findByCommentId(any())).thenReturn(Optional.empty());
        doThrow(new RuntimeException("down")).when(index).deleteRow(any(), any(), any());
        assertDoesNotThrow(() -> svc.deleteComment(c1, me));
        verify(comments).hardDelete(any(), any(), eq(c1));
    }

    @Test void withoutTheIndexBeanTheServiceWorksAsBefore() {
        ReflectionTestUtils.setField(svc, "byAuthorRepo", null);
        assertDoesNotThrow(() -> svc.createComment(postId, me, "hello", null, null));
    }

    // ── comment likes ────────────────────────────────────────────────────────

    final CommentReactionByUserRepository likeIndex = mock(CommentReactionByUserRepository.class);
    final CommentReactionRepository likeRows = mock(CommentReactionRepository.class);
    final CqlOperations cql = mock(CqlOperations.class);
    final CounterService counterService = mock(CounterService.class);

    CassandraReactionService reactions() {
        CassandraReactionService r = mock(CassandraReactionService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(r, "commentReactionRepo", likeRows);
        ReflectionTestUtils.setField(r, "cqlOperations", cql);
        ReflectionTestUtils.setField(r, "counterService", counterService);
        ReflectionTestUtils.setField(r, "realtimePublisher", mock(ak.dev.nibras.app.post.realtime.PostRealtimePublisher.class));
        ReflectionTestUtils.setField(r, "commentReactionByUserRepo", likeIndex);
        return r;
    }

    @Test void likeAndUnlikeOfACommentWriteAndRemoveTheMineRow() {
        CassandraReactionService r = reactions();
        UUID comment = UUID.randomUUID();
        // like
        when(likeRows.find(comment, me)).thenReturn(Optional.empty());
        when(cql.execute(startsWith("INSERT INTO comment_reactions_by_comment"), any(), any(), any())).thenReturn(true);
        try { r.toggleCommentReaction(comment, postId, me); } catch (RuntimeException ignored) { /* the notification half needs the whole app */ }
        ArgumentCaptor<CommentReactionByUserEntity> c = ArgumentCaptor.forClass(CommentReactionByUserEntity.class);
        verify(likeIndex).save(c.capture());
        assertEquals(me, c.getValue().getUserId());
        assertEquals(comment, c.getValue().getCommentId());
        assertEquals(postId, c.getValue().getPostId());
        // unlike: the row is addressed by the time the like was made, not by now
        Instant liked = Instant.parse("2026-12-05T00:00:00.321Z");
        when(likeRows.find(comment, me)).thenReturn(Optional.of(CommentReactionEntity.builder().commentId(comment).userId(me).createdAt(liked).build()));
        when(cql.execute(startsWith("DELETE FROM comment_reactions_by_comment"), any(), any())).thenReturn(true);
        r.removeCommentReaction(comment, postId, me);
        verify(likeIndex).deleteRow(me, liked, comment);
    }

    @Test void aLikeThatLostTheRaceWritesNoIndexRow() {
        CassandraReactionService r = reactions();
        UUID comment = UUID.randomUUID();
        when(likeRows.find(comment, me)).thenReturn(Optional.empty());
        when(cql.execute(startsWith("INSERT INTO comment_reactions_by_comment"), any(), any(), any())).thenReturn(false);
        assertTrue(r.toggleCommentReaction(comment, postId, me));
        verifyNoInteractions(likeIndex);
    }

    @Test void restoreKeepsTheOriginalTimeAndNeverInTheFuture() {
        CassandraReactionService r = reactions();
        UUID comment = UUID.randomUUID();
        Instant original = Instant.parse("2026-12-05T00:00:00.321Z");
        when(cql.execute(startsWith("INSERT INTO comment_reactions_by_comment"), any(), any(), any())).thenReturn(true);
        assertTrue(r.restoreCommentReaction(comment, postId, me, original));
        verify(cql).execute(startsWith("INSERT INTO comment_reactions_by_comment"), eq(comment), eq(me), eq(original));
        verify(likeIndex).save(argThat(e -> original.equals(e.getCreatedAt())));
        verify(counterService).incrementCommentReactions(comment);
        // already liked: nothing more is written, no second counter bump
        when(cql.execute(startsWith("INSERT INTO comment_reactions_by_comment"), any(), any(), any())).thenReturn(false);
        assertFalse(r.restoreCommentReaction(comment, postId, me, original));
        verify(counterService, times(1)).incrementCommentReactions(comment);
        // a time in the future is clamped to now
        Instant future = Instant.now().plusSeconds(86_400);
        assertFalse(CassandraReactionService.clampLikeTime(future).isAfter(Instant.now()));
        assertEquals(original, CassandraReactionService.clampLikeTime(original));
        assertNotNull(CassandraReactionService.clampLikeTime(null));
    }

    @Test void aFailingLikeIndexNeverFailsTheLike() {
        CassandraReactionService r = reactions();
        UUID comment = UUID.randomUUID();
        when(cql.execute(startsWith("INSERT INTO comment_reactions_by_comment"), any(), any(), any())).thenReturn(true);
        doThrow(new RuntimeException("down")).when(likeIndex).save(any());
        assertTrue(r.restoreCommentReaction(comment, postId, me, Instant.parse("2026-12-05T00:00:00Z")));
        verify(counterService).incrementCommentReactions(comment);
    }
}
