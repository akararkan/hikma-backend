package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaAssetStatusService;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static ak.dev.nibras.app.media.image.ImageTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The front door: validation, rollout, the multipart and presigned enrolment paths, backfill source, reprocess (spec §9, §14). */
class ImageOptimizationServiceTest {

    ImageOptimizationProperties props;
    ImageStore store;
    ImageJobPublisher publisher;
    S3StorageService storage;
    MediaAssetStatusService assetStatus;
    MediaAssetRepository assetRepo;
    RateLimiter rateLimiter;
    ImageOptimizationService service;
    final UUID owner = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        store = mock(ImageStore.class);
        publisher = mock(ImageJobPublisher.class);
        storage = mock(S3StorageService.class);
        assetStatus = mock(MediaAssetStatusService.class);
        assetRepo = mock(MediaAssetRepository.class);
        rateLimiter = mock(RateLimiter.class);
        service = new ImageOptimizationService(props, store, publisher, storage, assetStatus, assetRepo, rateLimiter, new SimpleMeterRegistry());
    }

    private String codeOf(Runnable r) {
        try { r.run(); return null; } catch (AppException e) { return e.getErrorCode(); }
    }

    private ImageOptimizationService.UploadUrlRequest req(String mime, long size, String surface) {
        return new ImageOptimizationService.UploadUrlRequest(mime, size, null, surface, "photo.jpg");
    }

    // ── presigned path validation ────────────────────────────────────────────

    @Test @DisplayName("mode OFF: the presigned path is closed with a stable code")
    void offIsClosed() {
        props.setMode("OFF");
        assertThat(codeOf(() -> service.uploadUrl(owner, req("image/jpeg", 1000, null), MediaTier.HIGH))).isEqualTo("IMAGE_PIPELINE_DISABLED");
    }

    @Test @DisplayName("HEIC/HEIF are refused with IMAGE_HEIC_UNSUPPORTED (the app converts to JPEG first)")
    void heicRefused() {
        assertThat(codeOf(() -> service.uploadUrl(owner, req("image/heic", 1000, null), MediaTier.HIGH))).isEqualTo("IMAGE_HEIC_UNSUPPORTED");
        assertThat(codeOf(() -> service.uploadUrl(owner, req("IMAGE/HEIF", 1000, null), MediaTier.HIGH))).isEqualTo("IMAGE_HEIC_UNSUPPORTED");
    }

    @Test @DisplayName("an unsupported MIME (svg, pdf, empty) is refused")
    void unsupportedMime() {
        for (String m : new String[]{"image/svg+xml", "application/pdf", "", null})
            assertThat(codeOf(() -> service.uploadUrl(owner, req(m, 1000, null), MediaTier.HIGH))).isEqualTo("IMAGE_FORMAT_UNSUPPORTED");
    }

    @Test @DisplayName("size limits: 0 and over-limit refused; the avatar surface has the stricter cap")
    void sizeLimits() {
        long max = props.getLimits().getMaxUploadBytes(), avatarMax = props.getLimits().getMaxAvatarBytes();
        assertThat(codeOf(() -> service.uploadUrl(owner, req("image/png", 0, null), MediaTier.HIGH))).isEqualTo("IMAGE_TOO_LARGE");
        assertThat(codeOf(() -> service.uploadUrl(owner, req("image/png", max + 1, null), MediaTier.HIGH))).isEqualTo("IMAGE_TOO_LARGE");
        assertThat(codeOf(() -> service.uploadUrl(owner, req("image/png", avatarMax + 1, "AVATAR"), MediaTier.HIGH))).isEqualTo("IMAGE_TOO_LARGE");
        assertThat(avatarMax).isLessThan(max);
    }

    @Test @DisplayName("a valid request creates a pending asset and returns a presigned PUT bound to the MIME, to the PRIVATE original key")
    void presignedHappyPath() {
        UUID assetId = UUID.randomUUID();
        MediaAsset asset = MediaAsset.builder().id(assetId).ownerId(owner).createdAt(LocalDateTime.of(2026, 12, 19, 10, 0)).build();
        when(assetStatus.createAsset(any(), any(), any(), any(), anyLong(), anyString(), any())).thenReturn(asset);
        when(storage.presignPut(anyString(), anyString(), anyInt())).thenReturn("https://r2.test/put?sig=1");
        var res = service.uploadUrl(owner, req("image/jpeg", 4_000_000, "POST_MEDIA"), MediaTier.HIGH);
        assertThat(res.imageId()).isEqualTo(assetId);
        assertThat(res.method()).isEqualTo("PUT");
        assertThat(res.headers()).containsEntry("Content-Type", "image/jpeg");
        assertThat(res.expiresInSeconds()).isEqualTo(props.getPresignMinutes() * 60);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).presignPut(key.capture(), eq("image/jpeg"), eq(props.getPresignMinutes()));
        assertThat(key.getValue()).startsWith("originals/2026/12/").contains(assetId.toString());
        verify(rateLimiter).check(eq("image-upload"), eq(owner), eq(props.getLimits().getUploadsPerUserPerHour()), any());
        verify(assetStatus).createAsset(eq(owner), eq(MediaAssetType.IMAGE), eq(MediaStatus.PENDING), any(), eq(4_000_000L), eq("image/jpeg"), eq(MediaTier.HIGH));
    }

    // ── complete() ───────────────────────────────────────────────────────────

    private MediaAsset asset(UUID id) {
        return MediaAsset.builder().id(id).ownerId(owner).mime("image/jpeg").createdAt(LocalDateTime.of(2026, 12, 19, 10, 0)).build();
    }

    @Test @DisplayName("complete(): somebody else's image is forbidden")
    void completeNotOwner() {
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset(id)));
        assertThatThrownBy(() -> service.complete(UUID.randomUUID(), id)).isInstanceOf(AppException.class);
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("complete() is idempotent: a second call returns the existing status and queues nothing")
    void completeIdempotent() {
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset(id)));
        when(store.find(id)).thenReturn(Optional.of(row(id, Status.PROCESSING, 1, "cfg", 0)));
        assertThat(service.complete(owner, id)).isEqualTo(Status.PROCESSING);
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("complete(): the object has not arrived → IMAGE_UPLOAD_MISSING, nothing queued")
    void completeMissingObject() {
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset(id)));
        when(store.find(id)).thenReturn(Optional.empty());
        when(storage.getObject(anyString(), anyString())).thenThrow(new RuntimeException("404"));
        assertThat(codeOf(() -> service.complete(owner, id))).isEqualTo("IMAGE_UPLOAD_MISSING");
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("complete(): the REAL stored size is checked; an oversize object is deleted and never queued")
    void completeOversizeDeleted() {
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset(id)));
        when(store.find(id)).thenReturn(Optional.empty());
        long over = props.getLimits().getMaxUploadBytes() + 1;
        when(storage.getObject(anyString(), anyString())).thenReturn(new S3StorageService.S3ObjectStream(new ByteArrayInputStream(new byte[1]), "image/jpeg", 1, "bytes 0-0/" + over, over, null));
        assertThat(codeOf(() -> service.complete(owner, id))).isEqualTo("IMAGE_TOO_LARGE");
        verify(storage).delete(anyString());
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("complete(): a valid upload marks the asset processing, records the row and queues BOTH lanes")
    void completeQueuesBothLanes() {
        UUID id = UUID.randomUUID();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset(id)));
        when(store.find(id)).thenReturn(Optional.empty()).thenReturn(Optional.of(row(id, Status.UPLOADED, 1, props.configHash(), 0)));
        when(storage.getObject(anyString(), anyString())).thenReturn(new S3StorageService.S3ObjectStream(new ByteArrayInputStream(new byte[1]), "image/jpeg", 1, "bytes 0-0/5000", 5000L, null));
        assertThat(service.complete(owner, id)).isEqualTo(Status.UPLOADED);
        verify(assetStatus).markProcessing(id);
        verify(store).create(eq(id), eq(owner), any(), eq("UPLOAD"), anyString(), any(), eq(5000L), eq("image/jpeg"), any(), eq(props.getProcessingVersion()), eq(props.configHash()), eq(Status.UPLOADED));
        verify(publisher).publish(any(), eq(Lane.FAST), eq(0));
        verify(publisher).publish(any(), eq(Lane.ENHANCE), eq(0));
    }

    // ── multipart enrolment & rollout ────────────────────────────────────────

    @Test @DisplayName("mode OFF: enrolment is a complete no-op (legacy pipeline untouched)")
    void offNoEnrol() {
        props.setMode("OFF");
        service.enrollFromIngest(UUID.randomUUID(), owner, new byte[]{1, 2, 3}, "image/jpeg", "a.jpg", MediaSurface.POST_MEDIA, MediaTier.HIGH);
        verifyNoInteractions(store, publisher, storage);
    }

    @Test @DisplayName("rollout 0%: nobody takes part; 100%: everybody does")
    void rolloutBounds() {
        props.setRolloutPercent(0);
        service.enrollFromIngest(UUID.randomUUID(), owner, new byte[]{1}, "image/png", "a.png", MediaSurface.POST_MEDIA, MediaTier.HIGH);
        verifyNoInteractions(store);
        props.setRolloutPercent(100);
        when(store.find(any())).thenReturn(Optional.of(row(UUID.randomUUID(), Status.UPLOADED, 1, "c", 0)));
        service.enrollFromIngest(UUID.randomUUID(), owner, new byte[]{1}, "image/png", "a.png", MediaSurface.POST_MEDIA, MediaTier.HIGH);
        verify(store).create(any(), eq(owner), eq("POST_MEDIA"), eq("UPLOAD"), anyString(), anyString(), eq(1L), eq("image/png"), any(), anyInt(), anyString(), eq(Status.UPLOADED));
    }

    @Test @DisplayName("rollout is STICKY: the same owner gets the same answer every time, and ~the configured share is in")
    void rolloutSticky() {
        props.setRolloutPercent(30);
        UUID u = UUID.randomUUID();
        boolean first = props.inRollout(u);
        for (int i = 0; i < 50; i++) assertThat(props.inRollout(u)).isEqualTo(first);
        int in = 0;
        for (int i = 0; i < 2000; i++) if (props.inRollout(UUID.randomUUID())) in++;
        assertThat(in).isBetween(450, 750);                       // ≈ 30% of 2000, loose bounds
    }

    @Test @DisplayName("the multipart path keeps the ORIGINAL privately (retain on), under originals/ with its content hash")
    void keepsOriginal() {
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.of(row(id, Status.UPLOADED, 1, "c", 0)));
        service.enrollFromIngest(id, owner, new byte[]{9, 9, 9}, "image/webp", "x.webp", MediaSurface.AVATAR, MediaTier.STANDARD);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).putBytes(any(), key.capture(), eq("image/webp"));
        assertThat(key.getValue()).startsWith("originals/").endsWith(".webp").contains(id.toString());
        verify(store).create(eq(id), eq(owner), eq("AVATAR"), eq("UPLOAD"), eq(key.getValue()), anyString(), eq(3L), eq("image/webp"), eq(MediaTier.STANDARD.imageLongEdge()), anyInt(), anyString(), eq(Status.UPLOADED));
    }

    @Test @DisplayName("retain-originals off: nothing is written to storage")
    void noRetention() {
        props.setRetainOriginals(false);
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.of(row(id, Status.UPLOADED, 1, "c", 0)));
        service.enrollFromIngest(id, owner, new byte[]{1}, "image/jpeg", "a.jpg", MediaSurface.POST_MEDIA, MediaTier.HIGH);
        verify(storage, never()).putBytes(any(), anyString(), anyString());
    }

    @Test @DisplayName("enrolment NEVER breaks an upload: any failure inside is swallowed")
    void enrolmentNeverThrows() {
        doThrow(new RuntimeException("r2 down")).when(storage).putBytes(any(), anyString(), anyString());
        service.enrollFromIngest(UUID.randomUUID(), owner, new byte[]{1}, "image/jpeg", "a.jpg", MediaSurface.POST_MEDIA, MediaTier.HIGH);
        verifyNoInteractions(publisher);
    }

    // ── backfill / reprocess ─────────────────────────────────────────────────

    @Test @DisplayName("backfill: an image with no retained original is created with source=LEGACY_RENDITION and NO sha")
    void backfillLegacySource() {
        UUID id = UUID.randomUUID();
        service.createLegacy(id, owner, "media/abc/jpeg_1440.jpg", "image/jpeg", 70_000L);
        verify(store).create(eq(id), eq(owner), isNull(), eq("LEGACY_RENDITION"), eq("media/abc/jpeg_1440.jpg"), isNull(), eq(70_000L), eq("image/jpeg"), isNull(), eq(props.getProcessingVersion()), eq(props.configHash()), eq(Status.UPLOADED));
    }

    @Test @DisplayName("reprocess: a READY image on the current version+config is left alone")
    void reprocessNoop() {
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.of(row(id, Status.READY, props.getProcessingVersion(), props.configHash(), 0)));
        assertThat(service.reprocess(id)).isFalse();
        verify(store, never()).bumpVersion(any(), anyInt(), anyString());
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("reprocess after a processingVersion bump: new version recorded and both lanes re-queued")
    void reprocessNewVersion() {
        UUID id = UUID.randomUUID();
        props.setProcessingVersion(2);
        var old = row(id, Status.READY, 1, "oldhash", 0);
        when(store.find(id)).thenReturn(Optional.of(old), Optional.of(row(id, Status.UPLOADED, 2, props.configHash(), 0)));
        assertThat(service.reprocess(id)).isTrue();
        verify(store).bumpVersion(id, 2, props.configHash());
        verify(publisher).publish(any(), eq(Lane.FAST), eq(0));
        verify(publisher).publish(any(), eq(Lane.ENHANCE), eq(0));
    }

    @Test @DisplayName("reprocess of an unknown image reports false")
    void reprocessUnknown() {
        when(store.find(any())).thenReturn(Optional.empty());
        assertThat(service.reprocess(UUID.randomUUID())).isFalse();
    }
}
