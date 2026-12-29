package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.service.MentionService;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.rabbitmq.event.user.MentionSource;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Replies, Facebook style (owner, 2026-12-26: "in every reply … add the replied user username … be careful of
 * notification"). The app starts a reply with "@name" of the person replied to. Each person hears about one reply
 * once: the person answered and the thread's first author get "replied to your comment", the replier never hears
 * about their own reply, and nobody who got "replied" also gets "mentioned you" for the same reply.
 */
class CommentReplyNotificationTest {

    final UUID postId = UUID.randomUUID(), root = UUID.randomUUID(), reply = UUID.randomUUID();
    final UUID ali = UUID.randomUUID();     // wrote the thread's first comment
    final UUID sara = UUID.randomUUID();    // wrote a reply in it
    final UUID omar = UUID.randomUUID();    // replies now
    CassandraCommentService service;
    CommentLookupRepository lookup = mock(CommentLookupRepository.class);
    CassandraNotificationService notifications = mock(CassandraNotificationService.class);
    MentionService mentions = mock(MentionService.class);
    UserRepository users = mock(UserRepository.class);

    @BeforeEach
    void wire() {
        service = mock(CassandraCommentService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "lookupRepo", lookup);
        ReflectionTestUtils.setField(service, "notificationService", notifications);
        ReflectionTestUtils.setField(service, "mentionService", mentions);
        ReflectionTestUtils.setField(service, "userRepo", users);
        ReflectionTestUtils.setField(service, "realtimePublisher", mock(PostRealtimePublisher.class));
        ReflectionTestUtils.setField(service, "feedSignals", mock(FeedSignals.class));
        when(lookup.findById(root)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(root)
                .postId(postId).authorId(ali).createdAt(Instant.now()).reply(false).build()));
        when(users.findById(any())).thenReturn(Optional.empty());
    }

    @Test
    void aReplyToSomeonesReplyTellsThemFirstThenTheThreadsAuthor() {
        assertEquals(List.of(sara, ali), List.copyOf(service.replyRecipients(root, omar, sara)));
    }

    @Test
    void aReplyToTheFirstCommentTellsItsAuthorOnce() {
        assertEquals(List.of(ali), List.copyOf(service.replyRecipients(root, omar, ali)));
    }

    @Test
    void nobodyHearsAboutTheirOwnReply() {
        assertEquals(List.of(sara), List.copyOf(service.replyRecipients(root, ali, sara)), "Ali answers Sara in his own thread");
        assertEquals(List.of(ali), List.copyOf(service.replyRecipients(root, sara, sara)), "Sara adds to her own reply");
        assertEquals(List.of(), List.copyOf(service.replyRecipients(root, ali, ali)), "Ali answers himself");
    }

    @Test
    void withoutTheTappedPersonOnlyTheThreadsAuthorIsTold() {
        // the moderation-release path does not keep who was tapped; their "@name" in the text still reaches them
        assertEquals(List.of(ali), List.copyOf(service.replyRecipients(root, omar, null)));
    }

    @Test
    void thePeopleToldAboutTheReplyAreNotAlsoToldTheyWereMentioned() {
        service.publishComment(postId, reply, root, omar, "@sara thanks, and @ali too", null, null, sara);

        verify(notifications, times(2)).deliverAsync(any(Supplier.class));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<UUID>> skip = ArgumentCaptor.forClass(Set.class);
        verify(mentions).scanAndPublish(eq("@sara thanks, and @ali too"), eq(MentionSource.POST_COMMENT), eq(reply),
                eq(postId), eq(omar), isNull(), eq(false), skip.capture());
        assertEquals(Set.of(sara, ali), skip.getValue());
    }

    @Test
    void aTopLevelCommentKeepsItsMentionsWhole() {
        when(lookup.findById(reply)).thenReturn(Optional.empty());
        service.publishComment(postId, reply, null, omar, "@sara look", null, null, null);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Set<UUID>> skip = ArgumentCaptor.forClass(Set.class);
        verify(mentions).scanAndPublish(anyString(), any(), any(), any(), any(), any(), anyBoolean(), skip.capture());
        assertEquals(Set.of(), skip.getValue());
    }
}
