package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.service.MediaAssetStatusService;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.moderation.safety.SafetyIntake;
import ak.dev.nibras.app.moderation.workflow.ModerationWorkflowService;
import ak.dev.nibras.app.moderation.workflow.WorkflowSourceReader;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.*;

import static ak.dev.nibras.app.media.image.ImageTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * BF3: posts and stories can be created from ids of images uploaded through the presigned optimization API — the URL
 * comes from the optimized variants, the upload goes through the same moderation intake as a multipart one, and legacy
 * ids keep working.
 */
class NewPipelineMediaIdsTest {

    final UUID owner = UUID.randomUUID();

    @Test @DisplayName("primary URL: legacy keys first; else optimized WebP → JPEG → AVIF; never an arbitrary key when an optimized one exists")
    void primaryUrlOrder() {
        assertThat(MediaVariants.primaryUrl(Map.of("feed", "F", "optLargeWebp", "W"))).isEqualTo("F");
        Map<String, String> opt = new LinkedHashMap<>();
        opt.put("optThumbWebp", "T");
        opt.put("optLargeAvif", "A");
        opt.put("optMediumJpeg", "MJ");
        opt.put("optLargeWebp", "LW");
        assertThat(MediaVariants.primaryUrl(opt)).isEqualTo("LW");
        opt.remove("optLargeWebp");
        assertThat(MediaVariants.primaryUrl(opt)).isEqualTo("MJ");
        opt.remove("optMediumJpeg");
        assertThat(MediaVariants.primaryUrl(opt)).isEqualTo("A");
        assertThat(MediaVariants.optimizedPrimaryUrl(Map.of("thumb", "t"))).isNull();
        assertThat(MediaVariants.primaryUrl(Map.of("thumb", "t"))).isEqualTo("t");          // old fallback kept
    }

    private PostMediaResolver resolver(MediaAsset asset, Map<String, String> variants, ImageStore store, ImageOptimizationProperties props) {
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        when(assets.findAllById(any())).thenReturn(List.of(asset));
        MediaVariantHydrator hydrator = mock(MediaVariantHydrator.class);
        when(hydrator.load(any())).thenReturn(variants == null ? Map.of()
                : Map.of(asset.getId(), new MediaVariantHydrator.VariantSet(variants, false, 1600, 1200, null, null)));
        PostMediaResolver r = new PostMediaResolver(assets, hydrator);
        r.setImagePipeline(store, props);
        return r;
    }

    private MediaAsset image(MediaStatus status) {
        return MediaAsset.builder().id(UUID.randomUUID()).ownerId(owner).type(MediaAssetType.IMAGE).status(status)
                .mime("image/jpeg").createdAt(LocalDateTime.now()).build();
    }

    @Test @DisplayName("post by new-pipeline id: the stored URL is the optimized WebP; legacy ids are unchanged")
    void resolvesOptimized() {
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        MediaAsset a = image(MediaStatus.READY);
        var res = resolver(a, Map.of("optLargeWebp", "/api/v1/media/images/x/v1/large.webp", "optLargeAvif", "/a.avif",
                "optThumbWebp", "/t.webp"), mock(ImageStore.class), props).resolve(owner, List.of(a.getId().toString()));
        assertThat(res.urls()).containsExactly("/api/v1/media/images/x/v1/large.webp");
        assertThat(res.types()).containsExactly("IMAGE");
        assertThat(res.ids()).containsExactly(a.getId().toString());

        MediaAsset legacy = image(MediaStatus.READY);
        var old = resolver(legacy, Map.of("feed", "/api/v1/media/media/l/feed.webp", "thumb", "/t"), null, null)
                .resolve(owner, List.of(legacy.getId().toString()));
        assertThat(old.urls()).containsExactly("/api/v1/media/media/l/feed.webp");
    }

    @Test @DisplayName("still optimizing → MEDIA_NOT_READY with a poll hint; pipeline not serving (SHADOW) → IMAGE_PIPELINE_NOT_ACTIVE")
    void notReadyExplained() {
        MediaAsset a = image(MediaStatus.PROCESSING);
        ImageStore store = mock(ImageStore.class);
        when(store.find(a.getId())).thenReturn(Optional.of(row(a.getId(), Status.PROCESSING, 1, "cfg", 0)));
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        assertThatThrownBy(() -> resolver(a, Map.of(), store, props).resolve(owner, List.of(a.getId().toString())))
                .isInstanceOfSatisfying(BadRequestException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("MEDIA_NOT_READY");
                    assertThat(e.getMessage()).contains("/api/v1/media/images/" + a.getId());
                });
        props.setMode("SHADOW");
        assertThatThrownBy(() -> resolver(a, Map.of(), store, props).resolve(owner, List.of(a.getId().toString())))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("IMAGE_PIPELINE_NOT_ACTIVE"));
        // someone else's id stays a neutral "not found" — the pipeline state is never revealed
        assertThatThrownBy(() -> resolver(a, Map.of(), store, props).resolve(UUID.randomUUID(), List.of(a.getId().toString())))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("MEDIA_NOT_FOUND"));
    }

    @Test @DisplayName("presigned complete(): the image enters the moderation workflow and the safety lane like a multipart upload")
    void completeEnrolsInModeration() {
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        ImageStore store = mock(ImageStore.class);
        MediaAssetRepository assetRepo = mock(MediaAssetRepository.class);
        S3StorageService storage = mock(S3StorageService.class);
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(MediaAsset.builder().id(id).ownerId(owner).mime("image/jpeg")
                .createdAt(LocalDateTime.of(2026, 12, 19, 10, 0)).build()));
        when(store.find(id)).thenReturn(Optional.empty()).thenReturn(Optional.of(row(id, Status.UPLOADED, 1, props.configHash(), 0)));
        when(storage.getObject(anyString(), anyString())).thenReturn(new S3StorageService.S3ObjectStream(
                new ByteArrayInputStream(new byte[1]), "image/jpeg", 1, "bytes 0-0/5000", 5000L, null));
        ImageOptimizationService svc = new ImageOptimizationService(props, store, mock(ImageJobPublisher.class), storage,
                mock(MediaAssetStatusService.class), assetRepo, mock(RateLimiter.class), new SimpleMeterRegistry());
        ModerationWorkflowService workflow = mock(ModerationWorkflowService.class);
        SafetyIntake safety = mock(SafetyIntake.class);
        svc.setModeration(workflow, safety);

        svc.complete(owner, id);
        verify(workflow).intake(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);
        verify(safety).enroll(id, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);

        // a failing intake never fails the upload (the workflow sweeper re-enrols)
        doThrow(new IllegalStateException("db")).when(workflow).intake(any(), any(), any(), any(), any());
        when(store.find(id)).thenReturn(Optional.empty()).thenReturn(Optional.of(row(id, Status.UPLOADED, 1, props.configHash(), 0)));
        assertThat(svc.complete(owner, id)).isEqualTo(Status.UPLOADED);
    }

    @Test @DisplayName("the malware step reads a presigned image's PRIVATE original (not a re-encoded variant)")
    void scanReadsPrivateOriginal() throws Exception {
        UUID id = UUID.randomUUID();
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        when(renditions.findByIdMediaId(id)).thenReturn(List.of());
        S3StorageService storage = mock(S3StorageService.class);
        when(storage.getObject("raw/" + id)).thenThrow(new RuntimeException("404"));
        when(storage.getObject("originals/x")).thenReturn(new S3StorageService.S3ObjectStream(new ByteArrayInputStream(new byte[]{9}), "image/jpeg", 1));
        ImageStore images = mock(ImageStore.class);
        when(images.find(id)).thenReturn(Optional.of(row(id, Status.READY, 1, "cfg", 0)));   // originalKey "originals/x"
        WorkflowSourceReader reader = new WorkflowSourceReader(renditions, storage);
        reader.setImages(images);
        var src = reader.open(id).orElseThrow();
        assertThat(src.key()).isEqualTo("originals/x");
        assertThat(src.in().readAllBytes()).containsExactly(9);
    }

    @Test @DisplayName("ACTIVE sync marks a presigned image's asset READY with its size; a legacy READY asset is left alone")
    void assetBecomesReady() {
        UUID id = UUID.randomUUID();
        ImageStore store = mock(ImageStore.class);
        when(store.find(id)).thenReturn(Optional.of(row(id, Status.READY, 1, "cfg", 0)));    // 1600×1200
        when(store.variants(eq(id), anyInt())).thenReturn(List.of(new ImageStore.StoredVariant(UUID.randomUUID(), "LARGE", "webp",
                "image/webp", 1080, 810, 50_000, 75, false, 4, "ssim", 96.0, false, null, null, "images/" + id + "/v1/large.webp", 1)));
        MediaAssetStatusService status = mock(MediaAssetStatusService.class);
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        MediaAsset processing = MediaAsset.builder().id(id).ownerId(owner).status(MediaStatus.PROCESSING).build();
        when(assets.findById(id)).thenReturn(Optional.of(processing));
        S3StorageService storage = mock(S3StorageService.class);
        when(storage.getPublicUrl(any())).thenAnswer(i -> "/api/v1/media/" + i.getArgument(0));
        ImageResultService svc = new ImageResultService(store, new ImageOptimizationProperties(), mock(MediaRenditionRepository.class),
                storage, new SimpleMeterRegistry());
        svc.setAssets(status, assets);

        svc.syncRenditions(id, 1);
        verify(status).markReady(id, 50_000L, 1600, 1200, null, null);

        reset(status);
        processing.setStatus(MediaStatus.READY);
        svc.syncRenditions(id, 1);
        verifyNoInteractions(status);
    }
}
