package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.dto.MediaDtos.UploadIntentRequest;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.entity.UploadSession;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.UploadSessionRepository;
import ak.dev.nibras.app.media.service.MediaAssetService;
import ak.dev.nibras.app.media.service.MediaAssetStatusService;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The 30 MiB rule at every API layer (spec §3.2, acceptance #1–#5): presign / upload-init, completion with the ACTUAL
 * stored size, the legacy presigned flow, chunked sessions. Rejection happens before anything is stored, queued or
 * processed, and an oversize stored object is deleted.
 */
class VideoSizeEnforcementTest {

    private static final long MAX = 31_457_280L;
    private static final UUID OWNER = UUID.randomUUID();

    private VideoProperties props;
    private VideoStore store;
    private VideoJobPublisher publisher;
    private S3StorageService storage;
    private MediaAssetStatusService assetStatus;
    private RateLimiter limiter;
    private VideoService service;

    @BeforeEach
    void setUp() {
        props = VideoProperties.defaults();
        props.setMode("ACTIVE");
        store = mock(VideoStore.class);
        publisher = mock(VideoJobPublisher.class);
        storage = mock(S3StorageService.class);
        assetStatus = mock(MediaAssetStatusService.class);
        limiter = mock(RateLimiter.class);
        service = new VideoService(props, store, publisher, storage, assetStatus, mock(MediaAssetRepository.class), id -> true, limiter, new SimpleMeterRegistry());
    }

    private static S3StorageService.S3ObjectStream objectOfSize(long total) {
        return new S3StorageService.S3ObjectStream(new ByteArrayInputStream(new byte[]{0}), "video/mp4", 1, "bytes 0-0/" + total, total, "etag");
    }

    private VideoRow pending(UUID id, long declared) {
        return new VideoRow(id, id, OWNER, "POST", "POST_MEDIA", "UPLOAD", "originals/2026/03/" + id + "/source.mp4", null, declared, null, "video/mp4",
                null, null, null, null, Status.PENDING_UPLOAD, 1, props.configHash(), null, null, 0, 0, null, false, null, null, null, 0, OffsetDateTime.now(), null, null);
    }

    // ── declared size (upload-init / presign) ─────────────────────────────────

    @Test @DisplayName("#1/#2 a declared 31,457,280 is accepted; 31,457,281 → 413 VIDEO_TOO_LARGE and nothing is stored or queued")
    void declaredBoundary() {
        service.assertDeclaredWithinLimit(OWNER, "post", MAX);                                // exactly the limit: fine
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.assertDeclaredWithinLimit(OWNER, "post", MAX + 1));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        assertThat(e.getStatus().value()).isEqualTo(413);
        assertThat(e.maxBytes()).isEqualTo(MAX);
        assertThat(e.receivedBytes()).isEqualTo(MAX + 1);
        verifyNoInteractions(publisher, storage, assetStatus);
        verify(limiter).check(eq("video-oversize"), eq(OWNER), anyInt(), any());                // the attempt is rate-limited
    }

    @Test @DisplayName("an empty declaration and a switched-off limit")
    void emptyAndOff() {
        assertThrows(VideoRejectedException.class, () -> service.assertDeclaredWithinLimit(OWNER, "post", 0));
        props.getLimits().setEnforce(false);
        service.assertDeclaredWithinLimit(OWNER, "post", MAX * 20);                           // legacy behaviour when enforcement is off
    }

    @Test @DisplayName("a per-use-case limit overrides the default")
    void perUseCase() {
        props.getUseCases().get("chat").setMaxUploadBytes(5_000_000L);
        service.assertDeclaredWithinLimit(OWNER, "chat", 5_000_000L);
        assertThrows(VideoRejectedException.class, () -> service.assertDeclaredWithinLimit(OWNER, "chat", 5_000_001L));
        service.assertDeclaredWithinLimit(OWNER, "reel", 20_000_000L);
    }

    @Test @DisplayName("upload-url: oversize is refused BEFORE any asset row is created; at the limit it signs the exact Content-Length")
    void uploadUrl() {
        var big = new VideoService.UploadUrlRequest("video/mp4", MAX + 1, null, "POST_MEDIA", null, "a.mp4", "VIDEO");
        assertThrows(VideoRejectedException.class, () -> service.uploadUrl(OWNER, big, MediaTier.HIGH));
        verifyNoInteractions(assetStatus);
        verify(store, never()).create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any());

        UUID id = UUID.randomUUID();
        MediaAsset asset = MediaAsset.builder().id(id).ownerId(OWNER).type(MediaAssetType.VIDEO).createdAt(java.time.LocalDateTime.now()).build();
        when(assetStatus.createAsset(eq(OWNER), eq(MediaAssetType.VIDEO), eq(MediaStatus.PENDING), any(), eq(MAX), eq("video/mp4"), any())).thenReturn(asset);
        when(storage.presignPutExact(anyString(), eq("video/mp4"), eq(MAX), anyInt())).thenReturn("https://r2.test/put?sig=1");
        var ok = new VideoService.UploadUrlRequest("video/mp4", MAX, null, "POST_MEDIA", null, "a.mp4", "VIDEO");
        var r = service.uploadUrl(OWNER, ok, MediaTier.HIGH);
        assertThat(r.videoId()).isEqualTo(id);
        assertThat(r.uploadUrl()).isEqualTo("https://r2.test/put?sig=1");
        assertThat(r.headers()).containsEntry("Content-Length", String.valueOf(MAX)).containsEntry("Content-Type", "video/mp4");
        assertThat(r.maxBytes()).isEqualTo(MAX);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).presignPutExact(key.capture(), anyString(), anyLong(), anyInt());
        assertThat(key.getValue()).startsWith("originals/").contains(id.toString());          // the PRIVATE original key
    }

    @Test @DisplayName("upload-url refuses a non-video MIME")
    void notAVideoMime() {
        var req = new VideoService.UploadUrlRequest("application/zip", 1000, null, "POST_MEDIA", null, "a.zip", "VIDEO");
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.uploadUrl(OWNER, req, MediaTier.HIGH));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.UNSUPPORTED_FORMAT);
    }

    // ── completion: the ACTUAL stored size ────────────────────────────────────

    @Test @DisplayName("#3 declared 10 MB but 40 MB arrived: the object is deleted, the row REJECTED, NO job queued, 413")
    void completeOversize() throws Exception {
        UUID id = UUID.randomUUID();
        VideoRow row = pending(id, 10_000_000L);
        when(store.find(id)).thenReturn(Optional.of(row));
        when(storage.getObject(eq(row.originalKey()), eq("bytes=0-0"))).thenReturn(objectOfSize(40_000_000L));

        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.complete(OWNER, id));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        assertThat(e.receivedBytes()).isEqualTo(40_000_000L);
        verify(storage).delete(row.originalKey());
        verify(store).cas(eq(id), eq(EnumSet.of(Status.PENDING_UPLOAD)), eq(Status.REJECTED), eq("VIDEO_TOO_LARGE"), anyString(), eq(0));
        verifyNoInteractions(publisher);
        verify(store, never()).ensureJob(any(), any(), anyInt(), any());
    }

    @Test @DisplayName("#1/#2 at completion: exactly 31,457,280 stored bytes are accepted and queued; one more byte is rejected")
    void completeBoundary() throws Exception {
        UUID ok = UUID.randomUUID();
        VideoRow okRow = pending(ok, MAX);
        when(store.find(ok)).thenReturn(Optional.of(okRow));
        when(storage.getObject(eq(okRow.originalKey()), eq("bytes=0-0"))).thenReturn(objectOfSize(MAX));
        assertThat(service.complete(OWNER, ok)).isEqualTo(Status.UPLOADED);
        verify(store).cas(eq(ok), eq(EnumSet.of(Status.PENDING_UPLOAD)), eq(Status.UPLOADED), isNull(), isNull(), eq(0));
        verify(publisher, times(2)).publish(any(), any(), eq(0));                              // FAST + ENHANCE
        verify(storage, never()).delete(anyString());

        UUID bad = UUID.randomUUID();
        VideoRow badRow = pending(bad, MAX);                                                    // honest declaration, but …
        when(store.find(bad)).thenReturn(Optional.of(badRow));
        when(storage.getObject(eq(badRow.originalKey()), eq("bytes=0-0"))).thenReturn(objectOfSize(MAX + 1));   // … one byte too many arrived
        assertThrows(VideoRejectedException.class, () -> service.complete(OWNER, bad));
        verify(storage).delete(badRow.originalKey());
        verify(publisher, times(2)).publish(any(), any(), eq(0));                              // still only the first video's two jobs
    }

    @Test @DisplayName("a stored size that differs from the declared one (but is within the limit) is SIZE_MISMATCH: deleted, rejected, no job")
    void completeSizeMismatch() throws Exception {
        UUID id = UUID.randomUUID();
        VideoRow row = pending(id, 10_000_000L);
        when(store.find(id)).thenReturn(Optional.of(row));
        when(storage.getObject(eq(row.originalKey()), eq("bytes=0-0"))).thenReturn(objectOfSize(12_000_000L));
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.complete(OWNER, id));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.SIZE_MISMATCH);
        assertThat(e.getStatus().value()).isEqualTo(400);
        verify(storage).delete(row.originalKey());
        verifyNoInteractions(publisher);
    }

    @Test @DisplayName("completing before the bytes arrived is refused (UPLOAD_MISSING); completing twice is idempotent; someone else's video is forbidden")
    void completeEdgeCases() throws Exception {
        UUID id = UUID.randomUUID();
        VideoRow row = pending(id, 1000);
        when(store.find(id)).thenReturn(Optional.of(row));
        when(storage.getObject(eq(row.originalKey()), eq("bytes=0-0"))).thenThrow(new IllegalStateException("404"));
        when(storage.list(eq(row.originalKey()), anyInt())).thenReturn(java.util.List.of());
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.complete(OWNER, id));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.UPLOAD_MISSING);
        verifyNoInteractions(publisher);

        VideoRow queued = new VideoRow(id, id, OWNER, "POST", null, "UPLOAD", "k", null, 1000L, 1000L, "video/mp4", null, null, null, null, Status.UPLOADED, 1, "h",
                null, null, 0, 0, null, false, null, null, null, 0, OffsetDateTime.now(), null, null);
        when(store.find(id)).thenReturn(Optional.of(queued));
        assertThat(service.complete(OWNER, id)).isEqualTo(Status.UPLOADED);
        verifyNoInteractions(publisher);

        assertThrows(ak.dev.nibras.app.common.exception.ForbiddenException.class, () -> service.complete(UUID.randomUUID(), id));
    }

    // ── the legacy presigned flow ─────────────────────────────────────────────

    @Test @DisplayName("#2 legacy upload-intent: a declared oversize video is refused with the 413 contract before any asset row is saved")
    void legacyIntentOversize() {
        MediaAssetRepository assetRepo = mock(MediaAssetRepository.class);
        MediaAssetService legacy = new MediaAssetService(assetRepo, mock(ak.dev.nibras.app.media.repository.MediaRenditionRepository.class),
                mock(ak.dev.nibras.app.media.event.MediaEventPublisher.class), mock(ak.dev.nibras.app.media.service.MediaDeleteService.class), storage,
                new MediaProperties(), mock(ak.dev.nibras.app.media.service.MediaQuotaService.class), service);
        VideoRejectedException e = assertThrows(VideoRejectedException.class,
                () -> legacy.uploadIntent(OWNER, new UploadIntentRequest("video/mp4", MAX + 1, null, "VIDEO"), MediaTier.HIGH));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        verify(assetRepo, never()).save(any());
        verifyNoInteractions(storage);
    }

    private MediaAssetService legacyService(MediaAssetRepository assetRepo) {
        return new MediaAssetService(assetRepo, mock(ak.dev.nibras.app.media.repository.MediaRenditionRepository.class),
                mock(ak.dev.nibras.app.media.event.MediaEventPublisher.class), mock(ak.dev.nibras.app.media.service.MediaDeleteService.class), storage,
                new MediaProperties(), mock(ak.dev.nibras.app.media.service.MediaQuotaService.class), service);
    }

    @Test @DisplayName("ACTIVE: the legacy upload-intent is taken over — same response shape, a PRIVATE original key, exact-length presign, nothing in raw/")
    void legacyIntentTakenOver() {
        UUID id = UUID.randomUUID();
        MediaAsset asset = MediaAsset.builder().id(id).ownerId(OWNER).type(MediaAssetType.VIDEO).createdAt(java.time.LocalDateTime.now()).build();
        when(assetStatus.createAsset(eq(OWNER), eq(MediaAssetType.VIDEO), eq(MediaStatus.PENDING), any(), eq(20_000_000L), eq("video/mp4"), any())).thenReturn(asset);
        when(storage.presignPutExact(anyString(), eq("video/mp4"), eq(20_000_000L), anyInt())).thenReturn("https://r2.test/put?exact");
        var r = legacyService(mock(MediaAssetRepository.class)).uploadIntent(OWNER, new UploadIntentRequest("video/mp4", 20_000_000L, null, "VIDEO"), MediaTier.HIGH);
        assertThat(r.mediaId()).isEqualTo(id);
        assertThat(r.presignedPutUrl()).isEqualTo("https://r2.test/put?exact");
        assertThat(r.deduped()).isFalse();
        verify(store).create(eq(id), eq(id), eq(OWNER), eq("post"), any(), eq("UPLOAD"), startsWith("originals/"), any(), eq(20_000_000L), any(), eq("video/mp4"), anyInt(), any(), eq(Status.PENDING_UPLOAD));
        verify(storage, never()).presignPut(anyString(), anyString(), anyInt());
    }

    @Test @DisplayName("OFF: the legacy intent flow is untouched (raw/ key, plain presign) apart from the 30 MiB check")
    void legacyIntentUntouchedWhenOff() {
        props.setMode("OFF");
        UUID id = UUID.randomUUID();
        MediaAssetRepository assetRepo = mock(MediaAssetRepository.class);
        when(assetRepo.save(any())).thenAnswer(inv -> { MediaAsset a = inv.getArgument(0); a.setId(id); return a; });
        when(storage.presignPut(eq("raw/" + id), eq("video/mp4"), anyInt())).thenReturn("https://r2.test/put?legacy");
        var r = legacyService(assetRepo).uploadIntent(OWNER, new UploadIntentRequest("video/mp4", 20_000_000L, null, "VIDEO"), MediaTier.HIGH);
        assertThat(r.presignedPutUrl()).isEqualTo("https://r2.test/put?legacy");
        verify(store, never()).create(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(), any());
    }

    @Test @DisplayName("legacy complete delegates to the new pipeline for a video it created, and to the stored-size check otherwise")
    void legacyCompleteDelegates() {
        UUID id = UUID.randomUUID();
        MediaAssetRepository assetRepo = mock(MediaAssetRepository.class);
        MediaAsset asset = MediaAsset.builder().id(id).ownerId(OWNER).type(MediaAssetType.VIDEO).status(MediaStatus.PENDING).build();
        when(assetRepo.findById(id)).thenReturn(Optional.of(asset));
        VideoRow row = pending(id, 1000);
        when(store.find(id)).thenReturn(Optional.of(row));
        when(storage.getObject(eq(row.originalKey()), eq("bytes=0-0"))).thenReturn(objectOfSize(1000));
        legacyService(assetRepo).complete(OWNER, id);
        verify(store).cas(eq(id), eq(EnumSet.of(Status.PENDING_UPLOAD)), eq(Status.UPLOADED), isNull(), isNull(), eq(0));
        verify(publisher, times(2)).publish(any(), any(), eq(0));

        // a video the new pipeline does NOT own: the legacy flow still verifies the real stored size first
        UUID other = UUID.randomUUID();
        MediaAsset legacyAsset = MediaAsset.builder().id(other).ownerId(OWNER).type(MediaAssetType.VIDEO).status(MediaStatus.PENDING).build();
        when(assetRepo.findById(other)).thenReturn(Optional.of(legacyAsset));
        when(store.find(other)).thenReturn(Optional.empty());
        when(storage.getObject(eq("raw/" + other), eq("bytes=0-0"))).thenReturn(objectOfSize(MAX + 1));
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> legacyService(assetRepo).complete(OWNER, other));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        verify(storage).delete("raw/" + other);
    }

    @Test @DisplayName("legacy complete: a small declared size but a big upload is caught by the stored-size check; the raw object is deleted")
    void legacyCompleteVerifiesActualSize() throws Exception {
        UUID id = UUID.randomUUID();
        when(storage.getObject(eq("raw/" + id), eq("bytes=0-0"))).thenReturn(objectOfSize(MAX + 5));
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.verifyLegacyUpload(OWNER, id, "raw/" + id));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        verify(storage).delete("raw/" + id);
        verify(assetStatus).markFailed(eq(id), eq(MediaStatus.FAILED_VALIDATION), anyString());

        UUID fine = UUID.randomUUID();
        when(storage.getObject(eq("raw/" + fine), eq("bytes=0-0"))).thenReturn(objectOfSize(MAX));
        service.verifyLegacyUpload(OWNER, fine, "raw/" + fine);
        verify(storage, never()).delete("raw/" + fine);
    }

    // ── chunked / resumable sessions (#4) ─────────────────────────────────────

    private UploadSessionService sessions(MediaProperties mp, UploadSessionRepository repo) {
        return new UploadSessionService(mp, mock(MediaIngestService.class), repo, service);
    }

    @Test @DisplayName("a resumable session whose declared total exceeds the limit is refused at INIT — no chunk is ever accepted")
    void sessionInit() {
        MediaProperties mp = new MediaProperties();
        mp.getUploads().setSessionDir(System.getProperty("java.io.tmpdir") + "/video-test-sessions-" + UUID.randomUUID());
        UploadSessionRepository repo = mock(UploadSessionRepository.class);
        UploadSessionService s = sessions(mp, repo);
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> s.init(OWNER, "POST_MEDIA", "clip.mp4", "video/mp4", MAX + 1));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        verify(repo, never()).save(any());
        // the exact limit opens a session
        assertThat(s.init(OWNER, "POST_MEDIA", "clip.mp4", "video/mp4", MAX).totalChunks()).isGreaterThan(0);
        verify(repo).save(any());
        // a non-video of the same size is not subject to the video rule (the generic policy still applies, mocked away here)
        assertThat(s.init(OWNER, "POST_MEDIA", "doc.pdf", "application/pdf", MAX + 1).id()).isNotNull();
    }

    @Test @DisplayName("#4 a resumable video session that keeps sending past its chunk size is ABORTED: session deleted, chunks removed, 413")
    void sessionOverflowAborts() throws Exception {
        MediaProperties mp = new MediaProperties();
        java.nio.file.Path spool = Files.createTempDirectory("sess-");
        mp.getUploads().setSessionDir(spool.toString());
        mp.getUploads().setChunkBytes(10);
        UploadSessionRepository repo = mock(UploadSessionRepository.class);
        when(repo.countByOwnerId(OWNER)).thenReturn(0L);
        UploadSessionService s = sessions(mp, repo);
        var init = s.init(OWNER, "POST_MEDIA", "clip.mp4", "video/mp4", 25);
        ArgumentCaptor<UploadSession> saved = ArgumentCaptor.forClass(UploadSession.class);
        verify(repo).save(saved.capture());
        when(repo.findByIdAndOwnerId(init.id(), OWNER)).thenReturn(Optional.of(saved.getValue()));

        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> s.putChunk(OWNER, init.id(), 0, new ByteArrayInputStream(new byte[11])));
        assertThat(e.videoCode()).isEqualTo(VideoErrorCode.VIDEO_TOO_LARGE);
        verify(repo).delete(saved.getValue());
        assertThat(Files.exists(spool.resolve(init.id().toString()))).isFalse();
        VideoJobProcessor.deleteTree(spool);
    }

    // ── the exact check the multipart path applies after parsing ──────────────

    @Test @DisplayName("#5 the parsed multipart part is checked exactly: 31,457,280 passes, 31,457,281 → 413")
    void multipartExact() {
        service.assertActualWithinLimit(OWNER, "post", MAX);
        VideoRejectedException e = assertThrows(VideoRejectedException.class, () -> service.assertActualWithinLimit(OWNER, "post", MAX + 1));
        assertThat(e.body("en").toString()).contains("VIDEO_TOO_LARGE").contains("video.upload.too_large");
    }

    @Test @DisplayName("the API role is never given a worker: with the worker flag off no consumer bean exists (the API never runs FFmpeg)")
    void workerIsOptIn() {
        assertThat(VideoProperties.defaults().getWorker().isEnabled()).isFalse();
        var cond = VideoWorker.class.getAnnotation(org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class);
        assertThat(cond.prefix()).isEqualTo("nibras.video.worker");
        assertThat(cond.name()).containsExactly("enabled");
        assertThat(cond.havingValue()).isEqualTo("true");
    }
}
