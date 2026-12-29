package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByPostEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CounterService;
import ak.dev.nibras.app.post.realtime.PostRealtimePublisher;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.cassandra.core.cql.CqlOperations;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The Activity page removes a like through {@link CassandraReactionService#removePostReaction}. Checked on the real
 * service: it lowers the count once, notifies nobody, and a second call is a no-op.
 */
class ActivityUnlikeSendsNoNotificationTest {

    final ReactionByPostRepository byPost = mock(ReactionByPostRepository.class);
    final ReactionByUserRepository byUser = mock(ReactionByUserRepository.class);
    final CounterService counters = mock(CounterService.class);
    final CassandraNotificationService notifications = mock(CassandraNotificationService.class);
    final CqlOperations cql = mock(CqlOperations.class);
    final CassandraReactionService service = new CassandraReactionService(byPost, byUser,
            mock(CommentReactionRepository.class), counters, mock(PostRealtimePublisher.class),
            mock(PostByIdRepository.class), mock(CommentLookupRepository.class), mock(UserRepository.class),
            notifications, cql, mock(AuthorAffinityService.class), mock(FeedSignals.class));

    @Test void unlikeLowersTheCountOnceAndNotifiesNobody() {
        UUID post = UUID.randomUUID(), me = UUID.randomUUID();
        Instant likedAt = Instant.parse("2026-12-20T10:00:00Z");
        when(byPost.find(post, me)).thenReturn(Optional.of(new ReactionByPostEntity(post, me, likedAt)),
                Optional.of(new ReactionByPostEntity(post, me, likedAt)), Optional.empty());
        when(cql.execute(startsWith("DELETE FROM reactions_by_post"), any(Object[].class))).thenReturn(true);

        service.removePostReaction(post, me);
        service.removePostReaction(post, me);                              // already removed: no-op

        verify(counters, times(1)).decrementPostReactions(post);
        verify(byUser).delete(me, likedAt, post);
        verify(counters, never()).incrementPostReactions(any());
        verifyNoInteractions(notifications);
    }
}
