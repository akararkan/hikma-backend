package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Paint-before-bytes data from the optimized-image pipeline reaches post media only when it is ACTIVE — and never on a failure. */
class MediaVariantHydratorPlaceholderTest {

    final UUID id = UUID.randomUUID();
    MediaAssetRepository assets;
    ImageStore imageStore;
    ImageOptimizationProperties props;
    MediaVariantHydrator hydrator;

    @BeforeEach
    void setUp() {
        assets = mock(MediaAssetRepository.class);
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        when(renditions.findByIdMediaIdIn(any())).thenReturn(List.of());
        MediaAsset a = MediaAsset.builder().id(id).ownerId(UUID.randomUUID()).status(MediaStatus.READY).width(1600).height(1200)
                .blurhash("LEGACYBLUR").createdAt(LocalDateTime.now()).build();
        when(assets.findAllById(any())).thenReturn(List.of(a));
        imageStore = mock(ImageStore.class);
        when(imageStore.placeholders(any())).thenReturn(Map.of(id, new ImageModel.Placeholder("thumbhash", "3OcRJYB4d3h/iIeHeEh3eIhw+j3A", "#002147")));
        props = new ImageOptimizationProperties();
        hydrator = new MediaVariantHydrator(assets, renditions, new MediaCdnRewriter(new MediaProperties()));
        ReflectionTestUtils.setField(hydrator, "imageStore", imageStore);
        ReflectionTestUtils.setField(hydrator, "imageProps", props);
    }

    @Test @DisplayName("ACTIVE: the image's ThumbHash and dominant colour ride along; the legacy blurhash stays for old clients")
    void activeCarriesPlaceholder() {
        props.setMode("ACTIVE");
        var set = hydrator.load(Set.of(id)).get(id);
        assertThat(set.thumbhash()).isEqualTo("3OcRJYB4d3h/iIeHeEh3eIhw+j3A");
        assertThat(set.dominantColor()).isEqualTo("#002147");
        assertThat(set.blurhash()).isEqualTo("LEGACYBLUR");
    }

    @Test @DisplayName("SHADOW / OFF: no extra query, legacy shape only")
    void notActiveIsLegacy() {
        for (String m : new String[]{"SHADOW", "OFF"}) {
            props.setMode(m);
            var set = hydrator.load(Set.of(id)).get(id);
            assertThat(set.thumbhash()).isNull();
            assertThat(set.dominantColor()).isNull();
            assertThat(set.blurhash()).isEqualTo("LEGACYBLUR");
        }
        verifyNoInteractions(imageStore);
    }

    @Test @DisplayName("a placeholder lookup failure is cosmetic: the set still loads without it")
    void failureIsSoft() {
        props.setMode("ACTIVE");
        when(imageStore.placeholders(any())).thenThrow(new RuntimeException("db hiccup"));
        var set = hydrator.load(Set.of(id)).get(id);
        assertThat(set).isNotNull();
        assertThat(set.thumbhash()).isNull();
        assertThat(set.blurhash()).isEqualTo("LEGACYBLUR");
    }

    @Test @DisplayName("without the pipeline beans (older wiring) the hydrator behaves exactly as before")
    void noPipelineBeans() {
        ReflectionTestUtils.setField(hydrator, "imageStore", null);
        assertThat(hydrator.load(Set.of(id)).get(id).thumbhash()).isNull();
    }
}
