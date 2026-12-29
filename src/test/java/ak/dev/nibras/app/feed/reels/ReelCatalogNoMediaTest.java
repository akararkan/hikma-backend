package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A reel with no linked media asset used to crash every single-reel read (media.get(null) on an immutable map). */
class ReelCatalogNoMediaTest {

    @Test
    void aReelWithoutALinkedMediaAssetLoadsWithTheDefaultDuration() {
        UUID id = UUID.randomUUID();
        PostByIdEntity p = new PostByIdEntity();
        p.setId(id); p.setAuthorId(UUID.randomUUID()); p.setPostType("REEL"); p.setStatus("PUBLISHED");
        p.setVisibility("PUBLIC"); p.setTextContent("hello #tag"); p.setCreatedAt(Instant.now());
        // no mediaIds at all
        PostByIdRepository posts = mock(PostByIdRepository.class);
        when(posts.findAllById(any(Iterable.class))).thenReturn(List.of(p));
        ReelStore store = mock(ReelStore.class);
        when(store.mediaInfo(any())).thenReturn(Map.of());          // immutable, exactly like the real "nothing to look up" answer
        ReelCatalog catalog = new ReelCatalog(posts, store, new FeedProperties());

        Map<UUID, ReelCatalog.ReelMeta> out = catalog.load(List.of(id));

        assertThat(out).containsKey(id);
        assertThat(out.get(id).durationMs()).isEqualTo(ReelCatalog.DEFAULT_DURATION_MS);
        assertThat(out.get(id).durationKnown()).isFalse();
    }
}
