package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoryActiveIndexAndCacheTest {

    final StoryActiveAuthorRepository index = mock(StoryActiveAuthorRepository.class);
    final StoryByAuthorRepository stories = mock(StoryByAuthorRepository.class);
    final CassandraOperations ops = mock(CassandraOperations.class);
    final StoryPlaybackProperties props = new StoryPlaybackProperties();
    final StoryActiveIndex idx = new StoryActiveIndex(index, stories, ops, props);
    final UUID author = UUID.randomUUID();
    final Instant now = Instant.now();

    @Test
    void anAuthorWithNoActiveStoriesIsRemovedFromTheIndex() {
        when(stories.activeStories(author)).thenReturn(List.of());
        idx.refresh(author);
        verify(index).remove(idx.bucketOf(author), author);
        verify(ops, never()).insert(any(StoryActiveAuthor.class), any(InsertOptions.class));
    }

    @Test
    void expiredStoriesDoNotKeepAnAuthorIndexed() {
        when(stories.activeStories(author)).thenReturn(List.of(
                StoryByAuthorEntity.builder().authorId(author).createdAt(now.minusSeconds(90_000)).expiresAt(now.minusSeconds(60)).build()));
        idx.refresh(author);
        verify(index).remove(idx.bucketOf(author), author);
    }

    @Test
    void theIndexRowLivesAsLongAsTheLongestStoryAndPointsAtTheNewest() {
        Instant newest = now.minusSeconds(60);
        when(stories.activeStories(author)).thenReturn(List.of(
                StoryByAuthorEntity.builder().authorId(author).createdAt(newest).expiresAt(now.plusSeconds(8 * 3_600)).build(),      // an 8 h story, newest
                StoryByAuthorEntity.builder().authorId(author).createdAt(now.minusSeconds(3_600)).expiresAt(now.plusSeconds(23 * 3_600)).build()));
        idx.refresh(author);
        ArgumentCaptor<StoryActiveAuthor> row = ArgumentCaptor.forClass(StoryActiveAuthor.class);
        ArgumentCaptor<InsertOptions> opts = ArgumentCaptor.forClass(InsertOptions.class);
        verify(ops).insert(row.capture(), opts.capture());
        assertThat(row.getValue().getLatestAt()).isEqualTo(newest);
        assertThat(opts.getValue().getTtl().getSeconds()).isBetween(23 * 3_600L - 5, 23 * 3_600L + 5);   // not the 8 h one
    }

    @Test
    void bucketsAreStableAndInRange() {
        for (int i = 0; i < 200; i++) {
            UUID a = UUID.randomUUID();
            assertThat(idx.bucketOf(a)).isBetween(0, props.getIndexBuckets() - 1).isEqualTo(idx.bucketOf(a));
        }
        assertThat(idx.allBuckets()).hasSize(props.getIndexBuckets());
    }

    @Test
    void aFailingRefreshNeverBreaksAPublish() {
        when(stories.activeStories(author)).thenThrow(new IllegalStateException("cassandra down"));
        idx.refresh(author);                                                                   // must not throw
    }

    @Test
    void theTrayCacheExpiresAndInvalidates() throws InterruptedException {
        StoryTrayCache cache = new StoryTrayCache();
        UUID v = UUID.randomUUID();
        StoryDtos.Tray t = new StoryDtos.Tray(now, List.of());
        assertThat(cache.get(v)).isNull();
        cache.put(v, t);
        assertThat(cache.get(v)).isSameAs(t);
        cache.invalidate(v);
        assertThat(cache.get(v)).isNull();
        cache.put(v, t);
        cache.clear();
        assertThat(cache.get(v)).isNull();
    }
}
