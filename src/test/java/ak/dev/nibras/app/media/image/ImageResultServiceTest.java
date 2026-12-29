package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static ak.dev.nibras.app.media.image.ImageTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

/** How a worker's result moves an image (spec §9): decisions, with the persistence mocked. SQL semantics are in ImageStoreResultIT. */
class ImageResultServiceTest {

    final UUID id = UUID.randomUUID();
    ImageStore store;
    MediaRenditionRepository renditions;
    S3StorageService storage;
    ImageOptimizationProperties props;
    ImageResultService service;

    @BeforeEach
    void setUp() {
        store = mock(ImageStore.class);
        renditions = mock(MediaRenditionRepository.class);
        storage = mock(S3StorageService.class);
        when(storage.getPublicUrl(any())).thenAnswer(i -> "https://cdn.test/" + i.getArgument(0));
        props = new ImageOptimizationProperties();
        props.setMode("SHADOW");
        service = new ImageResultService(store, props, renditions, storage, new SimpleMeterRegistry());
    }

    private void imageIs(Status s, int version) {
        when(store.find(id)).thenReturn(Optional.of(row(id, s, version, "cfg", 0)));
    }

    private void storedVariants(List<ImageModel.VariantResult> vs) {
        when(store.variants(eq(id), anyInt())).thenReturn(vs.stream().map(v -> new ImageStore.StoredVariant(UUID.randomUUID(), v.variant(), v.format(),
                v.mime(), v.width(), v.height(), v.sizeBytes(), v.quality(), v.lossless(), v.effort(), v.metric(),
                v.score() == null ? null : v.score().doubleValue(), v.noGain(), null, null, v.storageKey(), 1)).toList());
    }

    @Test @DisplayName("an unknown image (deleted meanwhile) is ignored, not an error")
    void unknownImage() {
        when(store.find(id)).thenReturn(Optional.empty());
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).isEmpty();
        verify(store, never()).upsertVariants(any(), anyInt(), any(), any());
    }

    @Test @DisplayName("a stale result (older processing version) changes nothing")
    void staleVersionIgnored() {
        imageIs(Status.UPLOADED, 2);
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).isEmpty();
        verify(store, never()).upsertVariants(any(), anyInt(), any(), any());
        verify(store, never()).cas(any(), anyCollection(), any(), any(), any(), anyInt());
    }

    @Test @DisplayName("garbage messages (null / no id / no lane) are ignored")
    void garbage() {
        assertThat(service.apply(null)).isEmpty();
        assertThat(service.apply(ok(null, "FAST", 1, "cfg", fastSet()))).isEmpty();
        assertThat(service.apply(ok(id, null, 1, "cfg", fastSet()))).isEmpty();
        verifyNoInteractions(store);
    }

    @Test @DisplayName("§9.3 the FAST lane's thumb+medium+large make the image READY and finish the FAST job")
    void fastLaneReady() {
        imageIs(Status.UPLOADED, 1);
        storedVariants(fastSet());
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).contains(Status.READY);
        verify(store).upsertVariants(eq(id), eq(1), eq(Lane.FAST), any());
        verify(store).cas(eq(id), anyCollection(), eq(Status.READY), isNull(), isNull(), eq(0));
        verify(store).finishJob(id, Lane.FAST, 1, "cfg", "DONE", null);
        verify(store).setAnalysis(eq(id), any());
    }

    @Test @DisplayName("an ENHANCE result that arrives BEFORE the FAST one leaves the image PARTIAL, then FAST completes it")
    void enhanceBeforeFast() {
        imageIs(Status.UPLOADED, 1);
        storedVariants(enhanceSet());
        assertThat(service.apply(ok(id, "ENHANCE", 1, "cfg", enhanceSet()))).contains(Status.PARTIAL);
        imageIs(Status.PARTIAL, 1);
        var all = new java.util.ArrayList<>(enhanceSet()); all.addAll(fastSet());
        storedVariants(all);
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).contains(Status.READY);
    }

    @Test @DisplayName("a duplicate of an already-applied message is harmless: same status, same writes (upsert), no downgrade")
    void duplicateIsIdempotent() {
        imageIs(Status.READY, 1);
        storedVariants(fastSet());
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).contains(Status.READY);
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", fastSet()))).contains(Status.READY);
        verify(store, times(2)).upsertVariants(eq(id), eq(1), eq(Lane.FAST), any());   // upsert on a natural key → idempotent
    }

    @Test @DisplayName("RETRY releases the claim (job back to QUEUED) and leaves the status alone")
    void retryReleasesClaim() {
        imageIs(Status.PROCESSING, 1);
        assertThat(service.apply(withStatus(id, "FAST", 1, "cfg", "RETRY", "STORAGE_READ"))).contains(Status.PROCESSING);
        verify(store).requeueJob(id, Lane.FAST, 1, "cfg", "STORAGE_READ");
        verify(store, never()).cas(any(), anyCollection(), any(), any(), any(), anyInt());
        verify(store, never()).finishJob(any(), any(), anyInt(), any(), any(), any());
    }

    @Test @DisplayName("REJECTED is permanent: status REJECTED with the code, BOTH lane jobs closed")
    void rejected() {
        imageIs(Status.PROCESSING, 1);
        assertThat(service.apply(withStatus(id, "FAST", 1, "cfg", "REJECTED", "IMAGE_SVG_REJECTED"))).contains(Status.REJECTED);
        verify(store).cas(eq(id), anyCollection(), eq(Status.REJECTED), eq("IMAGE_SVG_REJECTED"), eq("msg"), eq(0));
        verify(store).finishJob(id, Lane.FAST, 1, "cfg", "REJECTED", "IMAGE_SVG_REJECTED");
        verify(store).finishJob(id, Lane.ENHANCE, 1, "cfg", "REJECTED", "IMAGE_SVG_REJECTED");
    }

    @Test @DisplayName("FAILED on the FAST lane with nothing displayable → FAILED, job closed as FAILED")
    void failedFast() {
        imageIs(Status.PROCESSING, 1);
        storedVariants(List.of());
        assertThat(service.apply(withStatus(id, "FAST", 1, "cfg", "FAILED", "STORAGE_WRITE"))).contains(Status.FAILED);
        verify(store).finishJob(id, Lane.FAST, 1, "cfg", "FAILED", "STORAGE_WRITE");
        verify(store).cas(eq(id), anyCollection(), eq(Status.FAILED), eq("STORAGE_WRITE"), any(), eq(0));
    }

    @Test @DisplayName("a FAILED ENHANCE lane never takes a READY image away")
    void failedEnhanceKeepsReady() {
        imageIs(Status.READY, 1);
        storedVariants(fastSet());
        assertThat(service.apply(withStatus(id, "ENHANCE", 1, "cfg", "FAILED", "TIMEOUT"))).contains(Status.READY);
    }

    @Test @DisplayName("SHADOW mode records the result but never touches the rendition table clients read")
    void shadowDoesNotPublish() {
        props.setMode("SHADOW");
        imageIs(Status.UPLOADED, 1);
        storedVariants(fastSet());
        service.apply(ok(id, "FAST", 1, "cfg", fastSet()));
        verifyNoInteractions(renditions);
    }

    @Test @DisplayName("ACTIVE mode mirrors every stored variant into media_renditions as img_{variant}_{format} with a CDN url")
    void activePublishes() {
        props.setMode("ACTIVE");
        imageIs(Status.UPLOADED, 1);
        storedVariants(fastSet());
        service.apply(ok(id, "FAST", 1, "cfg", fastSet()));
        ArgumentCaptor<MediaRendition> c = ArgumentCaptor.forClass(MediaRendition.class);
        verify(renditions, times(4)).save(c.capture());
        assertThat(c.getAllValues()).extracting(r -> r.getId().getLabel())
                .containsExactlyInAnyOrder("img_thumb_webp", "img_medium_webp", "img_medium_jpeg", "img_large_webp");
        assertThat(c.getAllValues()).allSatisfy(r -> assertThat(r.getUrl()).startsWith("https://cdn.test/images/"));
    }

    @Test @DisplayName("PARTIAL is displayable: ACTIVE mirrors what exists so far; SHADOW still publishes nothing")
    void partialIsMirroredOnlyWhenActive() {
        imageIs(Status.UPLOADED, 1);
        storedVariants(List.of(variant("THUMB", "webp")));
        props.setMode("ACTIVE");
        assertThat(service.apply(ok(id, "FAST", 1, "cfg", List.of(variant("THUMB", "webp"))))).contains(Status.PARTIAL);
        verify(renditions, times(1)).save(any());
        props.setMode("SHADOW");
        reset(renditions);
        service.apply(ok(id, "FAST", 1, "cfg", List.of(variant("THUMB", "webp"))));
        verifyNoInteractions(renditions);
    }

    @Test @DisplayName("the message's own configHash wins over the row's when releasing/finishing a job")
    void configHashFromMessage() {
        imageIs(Status.PROCESSING, 1);
        service.apply(withStatus(id, "FAST", 1, "other-cfg", "RETRY", "X"));
        verify(store).requeueJob(id, Lane.FAST, 1, "other-cfg", "X");
    }
}
