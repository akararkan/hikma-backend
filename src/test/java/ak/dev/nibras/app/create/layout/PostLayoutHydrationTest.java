package ak.dev.nibras.app.create.layout;

import ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentReactionRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReactionByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.PostLayoutDto;
import ak.dev.nibras.app.post.dto.PostMediaDto;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What the hydrator hands to clients (docs/create/CREATE_FLOW.md section 7.1): the post's layout, the per-item shape and display
 * choices, and — for a post made before the create flow — nothing new at all (so old clients and old posts behave exactly as before).
 */
class PostLayoutHydrationTest {

    UserRepository users = mock(UserRepository.class);
    MediaVariantHydrator variants = mock(MediaVariantHydrator.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    PostHydrator hydrator;
    final UUID asset1 = UUID.randomUUID(), asset2 = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        hydrator = new PostHydrator(users, mock(KnowledgeVocabularyService.class), variants, mock(PostByIdRepository.class), counters,
                mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class), mock(CommentReactionRepository.class),
                mock(SaveLookupRepository.class));
        when(counters.findByPostId(any())).thenReturn(Optional.empty());
        when(users.findById(any())).thenReturn(Optional.empty());
        when(variants.load(any())).thenReturn(Map.of(
                asset1, new VariantSet(Map.of("thumb", "https://cdn/a-thumb.webp"), false, 3000, 3750, null, "LEHV6nWB2yk8pyo0adR*.7kCMdnj", false, null, "#3b5b7a"),
                asset2, new VariantSet(Map.of("thumb", "https://cdn/v-thumb.webp", "feed", "https://cdn/v.mp4"), false, 1080, 1920, 14_200, null, false, null, null)));
    }

    private PostByIdEntity post(String layoutJson) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID());
        p.setAuthorId(UUID.randomUUID());
        p.setPostType("EMBEDDED");
        p.setStatus("PUBLISHED");
        p.setMediaUrls(List.of("https://cdn/a.webp", "https://cdn/v.mp4"));
        p.setMediaTypes(List.of("IMAGE", "VIDEO"));
        p.setMediaIds(List.of(asset1.toString(), asset2.toString()));
        p.setCreatedAt(Instant.now());
        p.setLayoutJson(layoutJson);
        return p;
    }

    @Test
    void aCreateFlowPostCarriesItsLayoutAndEveryItemsShapeAndChoices() {
        String json = PostLayout.toJson(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 2), List.of(
                new PostLayout.ItemLayout("FIT", 0.5, 0.5, null), new PostLayout.ItemLayout("FILL", 0.4, 0.6, "A short clip")));
        PostResponse r = hydrator.hydrate(post(json));

        assertThat(r.layout()).isEqualTo(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 2));
        PostMediaDto photo = r.media().get(0), video = r.media().get(1);
        assertThat(photo.aspectRatio()).isEqualTo(0.8);          // 3000 / 3750
        assertThat(photo.width()).isEqualTo(3000);
        assertThat(photo.fitMode()).isEqualTo("FIT");
        assertThat(photo.focal().x()).isEqualTo(0.5);
        assertThat(photo.altText()).isNull();
        assertThat(photo.durationMs()).isNull();
        assertThat(photo.posterUrl()).isNull();          // a photo has no poster
        assertThat(photo.blurhash()).isEqualTo("LEHV6nWB2yk8pyo0adR*.7kCMdnj");
        assertThat(photo.dominantColor()).isEqualTo("#3b5b7a");

        assertThat(video.aspectRatio()).isEqualTo(0.5625);
        assertThat(video.fitMode()).isEqualTo("FILL");
        assertThat(video.focal().y()).isEqualTo(0.6);
        assertThat(video.altText()).isEqualTo("A short clip");
        assertThat(video.durationMs()).isEqualTo(14_200L);
        assertThat(video.durationSeconds()).isEqualTo(14);          // the old coarse field is unchanged
        assertThat(video.posterUrl()).isEqualTo("https://cdn/v-thumb.webp");
    }

    @Test
    void aPostFromBeforeTheCreateFlowHasNoLayoutAndNoChoicesSoOldBehaviorStays() {
        PostResponse r = hydrator.hydrate(post(null));
        assertThat(r.layout()).isNull();
        assertThat(r.media().get(0).fitMode()).isNull();
        assertThat(r.media().get(0).focal()).isNull();
        assertThat(r.media().get(0).altText()).isNull();
        // the real shape is still reported (it comes from the media asset, not from the layout)
        assertThat(r.media().get(0).aspectRatio()).isEqualTo(0.8);
        // and everything the old clients read is untouched
        assertThat(r.mediaUrls()).containsExactly("https://cdn/a.webp", "https://cdn/v.mp4");
        assertThat(r.media().get(0).url()).isEqualTo("https://cdn/a.webp");
    }

    @Test
    void brokenStoredLayoutJsonNeverBreaksAPostRead() {
        PostResponse r = hydrator.hydrate(post("{broken"));
        assertThat(r.layout()).isNull();
        assertThat(r.media()).hasSize(2);
    }

    @Test
    void anUnapprovedAssetStillHidesItsUrlAndTheShapeFieldsDoNotLeakItBack() {
        when(variants.load(any())).thenReturn(Map.of(
                asset1, new VariantSet(Map.of(), false, 3000, 3750, null, null, true, null, null),          // hidden: quarantined
                asset2, new VariantSet(Map.of(), false, 1080, 1920, 14_200, null, true, null, null)));
        PostResponse r = hydrator.hydrate(post(PostLayout.toJson(new PostLayoutDto("CAROUSEL", "FIRST", 0.8, 1), List.of())));
        assertThat(r.media().get(0).url()).isNull();
        assertThat(r.media().get(0).variants()).isEmpty();
        assertThat(r.media().get(1).posterUrl()).isNull();          // no variant URL, so no poster either
    }

    @Test
    void anItemWithoutAKnownSizeHasNoAspectRatioRatherThanAGuess() {
        when(variants.load(any())).thenReturn(Map.of(asset1, new VariantSet(Map.of(), false, null, null, null, null, false, null, null)));
        PostResponse r = hydrator.hydrate(post(null));
        assertThat(r.media().get(0).aspectRatio()).isNull();
    }
}
