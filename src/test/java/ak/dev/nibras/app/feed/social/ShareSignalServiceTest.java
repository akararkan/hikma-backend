package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.CassandraShareService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** A post sent in a message or put on a story counts as ONE share per person, post, kind and day. */
class ShareSignalServiceTest {

    final UUID sharer = UUID.randomUUID(), author = UUID.randomUUID(), post = UUID.randomUUID();
    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final CassandraShareService shares = mock(CassandraShareService.class);
    final AuthorAffinityService affinity = mock(AuthorAffinityService.class);
    final FeedProperties props = new FeedProperties();
    ShareSignalService svc;

    @BeforeEach
    void wire() {
        svc = new ShareSignalService(jdbc, posts, shares, affinity, props);
        when(posts.findById(post)).thenReturn(Optional.of(PostByIdEntity.builder().id(post).authorId(author).status("PUBLISHED").build()));
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), eq(Integer.class))).thenReturn(0);
        when(jdbc.update(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class))).thenReturn(1);
    }

    @Test
    void aShareInAMessageCountsOnceAsAnOrdinaryShare() {
        assertThat(svc.messageShared(sharer, "POST", post)).isTrue();
        verify(shares).recordShare(post, sharer, null);
        verify(affinity, never()).recordForPost(any(), any(), anyLong());                // weight 1.0: no extra
    }

    @Test
    void theSamePostToTenPeopleTheSameDayCountsOnce() {
        when(jdbc.update(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class))).thenReturn(1).thenReturn(0);
        assertThat(svc.messageShared(sharer, "POST", post)).isTrue();
        for (int i = 0; i < 9; i++) assertThat(svc.messageShared(sharer, "POST", post)).isFalse();
        verify(shares, times(1)).recordShare(post, sharer, null);
    }

    @Test
    void aStoryShareIsItsOwnKind() {
        assertThat(svc.storyShared(sharer, "REEL", post)).isTrue();
        verify(shares).recordShare(post, sharer, null);
    }

    @Test
    void yourOwnPostADeletedOrHeldPostAndOtherContentNeverCount() {
        assertThat(svc.messageShared(author, "POST", post)).isFalse();
        when(posts.findById(post)).thenReturn(Optional.of(PostByIdEntity.builder().id(post).authorId(author).status("DELETED").build()));
        assertThat(svc.messageShared(sharer, "POST", post)).isFalse();
        when(posts.findById(post)).thenReturn(Optional.of(PostByIdEntity.builder().id(post).authorId(author).status("PENDING_REVIEW").build()));
        assertThat(svc.storyShared(sharer, "POST", post)).isFalse();
        assertThat(svc.messageShared(sharer, "PROFILE", post)).isFalse();
        assertThat(svc.messageShared(sharer, "STORY", post)).isFalse();
        assertThat(svc.messageShared(sharer, null, post)).isFalse();
        verifyNoInteractions(shares);
    }

    @Test
    void aShareSpreeStopsCountingAtTheDailyCap() {
        props.getShares().setMaxPerUserPerDay(30);
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class), eq(Integer.class))).thenReturn(30);
        assertThat(svc.messageShared(sharer, "POST", post)).isFalse();
        verifyNoInteractions(shares);
        verify(jdbc, never()).update(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
    }

    @Test
    void theWeightScalesTheAffinityAndZeroTurnsTheKindOff() {
        props.getShares().setStoryWeight(0.6);
        assertThat(svc.storyShared(sharer, "POST", post)).isTrue();
        verify(affinity).recordForPost(sharer, post, -2L);                                // round(5 * 0.6) - 5
        props.getShares().setMessageWeight(0);
        assertThat(svc.messageShared(sharer, "POST", post)).isFalse();
        props.getShares().setEnabled(false);
        assertThat(svc.storyShared(sharer, "POST", post)).isFalse();
    }

    @Test
    void aFailureNeverEscapes() {
        when(jdbc.update(anyString(), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class))).thenThrow(new IllegalStateException("db down"));
        assertThat(svc.messageShared(sharer, "POST", post)).isFalse();
    }
}
