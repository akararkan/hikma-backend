package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaAssetStatusService;
import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.*;

/**
 * The video pipeline's front door (spec §3, §10). It never blocks an upload on processing and it is the single place the
 * <b>30 MiB rule</b> is applied on the API side:
 *
 * <ul>
 *   <li>{@link #assertDeclaredWithinLimit} — upload-init / presign / chunked-session init / multipart pre-check;</li>
 *   <li>{@link #complete} — the ACTUAL stored size is read from storage; an oversize object is DELETED, the row recorded as
 *       REJECTED, and no job is ever queued; a size that differs from the declared one is SIZE_MISMATCH;</li>
 *   <li>{@link #enrollFromIngest} — the multipart path already holds the bytes: keep a private original and queue.</li>
 * </ul>
 */
@Slf4j
@Service
public class VideoService {

    private final VideoProperties props;
    private final VideoStore store;
    private final VideoJobPublisher publisher;
    private final S3StorageService storage;
    private final MediaAssetStatusService assetStatus;
    private final MediaAssetRepository assetRepo;
    private final VideoExposureGate gate;
    private final RateLimiter rateLimiter;
    private final MeterRegistry meters;

    public VideoService(VideoProperties props, VideoStore store, VideoJobPublisher publisher, S3StorageService storage,
                        MediaAssetStatusService assetStatus, MediaAssetRepository assetRepo, VideoExposureGate gate,
                        RateLimiter rateLimiter, MeterRegistry meters) {
        this.props = props; this.store = store; this.publisher = publisher; this.storage = storage; this.assetStatus = assetStatus;
        this.assetRepo = assetRepo; this.gate = gate; this.rateLimiter = rateLimiter; this.meters = meters;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  the limit
    // ═════════════════════════════════════════════════════════════════════════

    /** ACTIVE and this owner is in the rollout: the new pipeline produces what clients play. */
    public boolean takesOver(UUID ownerId) { return props.active() && props.inRollout(ownerId); }

    /** The new pipeline produces this video's ladder (ACTIVE and enrolled) — the legacy worker must stand aside. */
    public boolean pipelineOwnsLadder(UUID assetId) { return props.active() && store.find(assetId).isPresent(); }

    public boolean limitEnforced() { return props.getLimits().isEnforce(); }

    public long limitFor(String useCase) { return props.maxUploadBytesFor(useCase); }

    /**
     * Rejects a declared size above the limit with the contract error (HTTP 413, {@code VIDEO_TOO_LARGE}) and counts the
     * attempt against the per-user oversize rate limit. Nothing is stored, queued or processed (spec §3.2).
     */
    public void assertDeclaredWithinLimit(UUID ownerId, String useCase, long declaredBytes) {
        if (!limitEnforced()) return;
        long max = limitFor(useCase);
        if (declaredBytes <= 0) throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, max, declaredBytes, "empty file");
        if (VideoLimits.exceeds(declaredBytes, max)) {
            meters.counter("video.upload.rejected", "code", "VIDEO_TOO_LARGE", "layer", "declared").increment();
            if (ownerId != null) rateLimiter.check("video-oversize", ownerId, props.getLimits().getOversizeAttemptsPerHour(), Duration.ofHours(1));
            throw VideoRejectedException.tooLarge(max, declaredBytes);
        }
    }

    /** The exact-size check of a stored file or a parsed multipart part. */
    public void assertActualWithinLimit(UUID ownerId, String useCase, long actualBytes) {
        if (!limitEnforced()) return;
        long max = limitFor(useCase);
        if (VideoLimits.exceeds(actualBytes, max)) {
            meters.counter("video.upload.rejected", "code", "VIDEO_TOO_LARGE", "layer", "actual").increment();
            if (ownerId != null) rateLimiter.check("video-oversize", ownerId, props.getLimits().getOversizeAttemptsPerHour(), Duration.ofHours(1));
            throw VideoRejectedException.tooLarge(max, actualBytes);
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  multipart path (the bytes are already here)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Called by the legacy ingest once the asset exists. Keeps the original privately (rule 2) and queues the worker.
     * Never throws — whatever goes wrong here must not turn a successful upload into a failed one.
     *
     * @return true when the new pipeline now owns the ladder (ACTIVE): the caller must then skip the legacy transcode
     */
    public boolean enrollFromIngest(UUID assetId, UUID ownerId, Path file, String mime, String fileName, MediaSurface surface, String sha256) {
        if (!props.inRollout(ownerId)) return false;
        try {
            String useCase = VideoLimits.useCaseOfSurface(surface == null ? null : surface.name(), false);
            long size = java.nio.file.Files.size(file);
            String key = VideoKeys.original(assetId, sha256 == null ? "source" : sha256, extOf(fileName, mime), ZonedDateTime.now(ZoneOffset.UTC));
            storage.putFile(file, key, mime == null ? "video/mp4" : mime);
            store.create(assetId, assetId, ownerId, useCase, surface == null ? null : surface.name(), "UPLOAD", key, sha256, size, size, mime,
                    props.getProcessingVersion(), props.configHash(), Status.UPLOADED);
            enqueue(assetId);
            meters.counter("video.enrolled", "path", "multipart", "mode", props.getMode()).increment();
            return props.active();
        } catch (Exception e) {
            meters.counter("video.enroll_failed").increment();
            log.warn("[VIDEO] could not enroll {} for the new pipeline (the legacy renditions are unaffected): {}", assetId, e.toString());
            return false;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  direct-to-storage path
    // ═════════════════════════════════════════════════════════════════════════

    public record UploadUrlRequest(String mime, long sizeBytes, String sha256, String surface, String useCase, String fileName, String type) { }

    public record UploadUrlResponse(UUID videoId, String uploadUrl, String method, Map<String, String> headers, int expiresInSeconds,
                                    long maxBytes, String status) { }

    /**
     * Presigned PUT straight to the private original key: the API never touches the bytes. The declared size is refused
     * above the limit; below it, the URL SIGNS the exact Content-Length where the storage provider supports that
     * ({@link S3StorageService#presignPutExact}), and {@link #complete} verifies the stored size either way.
     */
    public UploadUrlResponse uploadUrl(UUID ownerId, UploadUrlRequest req, MediaTier tier) {
        String useCase = req.useCase() == null ? VideoLimits.useCaseOfSurface(req.surface(), false) : req.useCase().toLowerCase(Locale.ROOT);
        assertDeclaredWithinLimit(ownerId, useCase, req.sizeBytes());
        rateLimiter.check("video-upload", ownerId, props.getLimits().getUploadsPerUserPerHour(), Duration.ofHours(1));
        String mime = req.mime() == null || req.mime().isBlank() ? "video/mp4" : req.mime().toLowerCase(Locale.ROOT).trim();
        if (!mime.startsWith("video/")) throw new VideoRejectedException(VideoErrorCode.UNSUPPORTED_FORMAT, null, null, mime);
        MediaAssetType type = MediaAssetType.parse(req.type(), MediaAssetType.VIDEO);
        if (!type.isVideo()) type = MediaAssetType.VIDEO;
        MediaAsset asset = assetStatus.createAsset(ownerId, type, MediaStatus.PENDING, req.sha256(), req.sizeBytes(), mime, tier == null ? MediaTier.HIGH : tier);
        String key = VideoKeys.original(asset.getId(), req.sha256() == null || req.sha256().isBlank() ? "source" : req.sha256(), extOf(req.fileName(), mime),
                asset.getCreatedAt() == null ? ZonedDateTime.now(ZoneOffset.UTC) : asset.getCreatedAt().atZone(ZoneOffset.UTC));
        store.create(asset.getId(), asset.getId(), ownerId, useCase, req.surface(), "UPLOAD", key, blankToNull(req.sha256()), req.sizeBytes(), null, mime,
                props.getProcessingVersion(), props.configHash(), Status.PENDING_UPLOAD);
        String url = storage.presignPutExact(key, mime, req.sizeBytes(), props.getPresignMinutes());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", mime);
        headers.put("Content-Length", String.valueOf(req.sizeBytes()));
        return new UploadUrlResponse(asset.getId(), url, "PUT", headers, props.getPresignMinutes() * 60, limitFor(useCase), "PENDING");
    }

    /** True when {@code videoId} was created by {@link #uploadUrl} (so legacy {@code complete} must delegate here). */
    public boolean owns(UUID videoId) { return store.find(videoId).isPresent(); }

    /**
     * Verifies the object really arrived and its ACTUAL size, then queues the jobs. Idempotent.
     * An oversize object is deleted and recorded REJECTED (no job); a size different from the declared one is SIZE_MISMATCH.
     */
    public Status complete(UUID ownerId, UUID videoId) {
        VideoRow row = store.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        if (!row.ownerId().equals(ownerId)) throw new ForbiddenException("Not your video.", "NOT_MEDIA_OWNER");
        if (row.status() != Status.PENDING_UPLOAD) return row.status();           // second call: already queued / decided

        Long actual = actualSize(row.originalKey());
        if (actual == null) throw new VideoRejectedException(VideoErrorCode.UPLOAD_MISSING, null, null, null);
        long max = limitFor(row.useCase().toLowerCase(Locale.ROOT));

        if (limitEnforced() && VideoLimits.exceeds(actual, max)) {
            reject(row, VideoErrorCode.VIDEO_TOO_LARGE, "stored object is " + actual + " bytes", actual);
            meters.counter("video.upload.rejected", "code", "VIDEO_TOO_LARGE", "layer", "completion").increment();
            rateLimiter.check("video-oversize", ownerId, props.getLimits().getOversizeAttemptsPerHour(), Duration.ofHours(1));
            throw VideoRejectedException.tooLarge(max, actual);
        }
        if (actual <= 0) {
            reject(row, VideoErrorCode.INVALID_VIDEO, "empty object", actual);
            throw new VideoRejectedException(VideoErrorCode.INVALID_VIDEO, max, actual, "empty file");
        }
        if (row.declaredSizeBytes() != null && row.declaredSizeBytes().longValue() != actual.longValue()) {   // Long vs Long: never compare references
            reject(row, VideoErrorCode.SIZE_MISMATCH, "declared " + row.declaredSizeBytes() + ", stored " + actual, actual);
            meters.counter("video.upload.rejected", "code", "SIZE_MISMATCH", "layer", "completion").increment();
            throw VideoRejectedException.sizeMismatch(row.declaredSizeBytes(), actual);
        }
        store.cas(videoId, EnumSet.of(Status.PENDING_UPLOAD), Status.UPLOADED, null, null, 0);
        store.setSha(videoId, row.originalSha256(), actual);
        assetStatus.markProcessing(videoId);
        enqueue(videoId);
        meters.counter("video.enrolled", "path", "presigned", "mode", props.getMode()).increment();
        return Status.UPLOADED;
    }

    /**
     * The legacy presigned flow ({@code assets/upload-intent} + {@code complete}) for a video the new pipeline does not own:
     * the same actual-size verification, so the 30 MiB rule cannot be bypassed by declaring a small size and uploading more.
     * Oversize → the raw object is deleted, the asset marked failed, 413; a missing object is left to the legacy worker's own handling.
     */
    public void verifyLegacyUpload(UUID ownerId, UUID assetId, String rawKey) {
        if (!limitEnforced()) return;
        Long actual;
        try { actual = actualSize(rawKey); } catch (RuntimeException e) { return; }
        if (actual == null) return;
        long max = limitFor("post");
        if (VideoLimits.exceeds(actual, max)) {
            try { storage.delete(rawKey); } catch (Exception ignored) { /* best effort */ }
            try { assetStatus.markFailed(assetId, MediaStatus.FAILED_VALIDATION, VideoMessages.text(VideoErrorCode.VIDEO_TOO_LARGE, "en", max, null)); } catch (Exception ignored) { /* best effort */ }
            meters.counter("video.upload.rejected", "code", "VIDEO_TOO_LARGE", "layer", "legacy-completion").increment();
            rateLimiter.check("video-oversize", ownerId, props.getLimits().getOversizeAttemptsPerHour(), Duration.ofHours(1));
            throw VideoRejectedException.tooLarge(max, actual);
        }
    }

    /** Oversize / mismatched / empty: the bytes are removed from storage, the row is kept as an abuse-monitoring record. */
    private void reject(VideoRow row, VideoErrorCode code, String detail, long actual) {
        try { if (row.originalKey() != null) storage.delete(row.originalKey()); } catch (Exception e) { log.warn("[VIDEO] could not delete rejected object {}: {}", row.originalKey(), e.getMessage()); }
        store.cas(row.id(), EnumSet.of(Status.PENDING_UPLOAD), Status.REJECTED, code.name(), detail, 0);
        try { assetStatus.markFailed(row.id(), MediaStatus.FAILED_VALIDATION, VideoMessages.text(code, "en", limitFor(row.useCase().toLowerCase(Locale.ROOT)), null)); }
        catch (Exception ignored) { /* the asset row is best effort */ }
        log.warn("[VIDEO] {} rejected at completion: {} ({})", row.id(), code, detail);
    }

    /** Actual stored size via a 1-byte ranged read; null when the object is not there. */
    Long actualSize(String key) {
        try {
            S3StorageService.S3ObjectStream s = storage.getObject(key, "bytes=0-0");
            try { if (s.inputStream() != null) s.inputStream().close(); } catch (Exception ignored) { /* nothing to read */ }
            return s.totalLength() != null ? s.totalLength() : s.contentLength();
        } catch (UnsupportedOperationException e) {
            throw e;
        } catch (Exception e) {
            // a zero-byte object answers a ranged read with 416 on some stores: fall back to the listing
            try {
                for (S3StorageService.StoredObject o : storage.list(key, 2)) if (o.key().equals(key)) return o.sizeBytes();
            } catch (Exception ignored) { /* not there */ }
            return null;
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  queueing, status, lifecycle
    // ═════════════════════════════════════════════════════════════════════════

    /** FAST first so the video becomes playable as early as possible (spec §10.3). */
    public void enqueue(UUID videoId) {
        VideoRow row = store.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        for (Lane lane : List.of(Lane.FAST, Lane.ENHANCE)) {
            store.ensureJob(videoId, lane, row.processingVersion(), row.configHash());
            publisher.publish(row, lane, 0);
        }
    }

    public boolean reprocess(UUID videoId) {
        VideoRow row = store.find(videoId).orElse(null);
        if (row == null || row.originalKey() == null) return false;
        int v = props.getProcessingVersion();
        String h = props.configHash();
        if (row.processingVersion() == v && row.configHash().equals(h) && row.status() == Status.READY) return false;
        store.bumpVersion(videoId, v, h);
        enqueue(videoId);
        return true;
    }

    public void promote(UUID videoId) {
        VideoRow row = store.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        store.ensureJob(videoId, Lane.PROMOTION, row.processingVersion(), row.configHash());
        store.requeueJob(videoId, Lane.PROMOTION, row.processingVersion(), row.configHash(), "promote");
        publisher.publish(row, Lane.PROMOTION, 0);
    }

    /**
     * Counts one view and, if that view carried the video over the promotion threshold, schedules its AV1 promotion right
     * away (the sweeper in {@link VideoPromotionJob} is the safety net). Scheduling is idempotent: the job row is created by
     * an atomic insert and only the caller that created it publishes, so a burst of views, a restart, or two instances never
     * queue the same promotion twice. The AV1 result still has to pass the same quality gate in the worker.
     */
    public void recordView(UUID videoId) {
        OptionalLong views = store.addViewReturning(videoId);
        if (views.isEmpty() || props.off() || !props.getPromotion().isEnabled()) return;
        long threshold = props.getPromotion().getAv1ViewThreshold();
        if (views.getAsLong() < threshold) return;
        store.promotionEligible(videoId, threshold).ifPresent(this::schedulePromotion);
    }

    /** @return true if this call scheduled the promotion (false: someone else already had). */
    boolean schedulePromotion(VideoRow row) {
        if (!store.ensureJobFresh(row.id(), Lane.PROMOTION, row.processingVersion(), row.configHash())) return false;
        publisher.publish(row, Lane.PROMOTION, 0);
        meters.counter("video.promotion.scheduled").increment();
        log.info("[VIDEO-PROMO] queued AV1 promotion for {} ({} views)", row.id(), row.viewCount());
        return true;
    }

    /** Cancels running work and removes every file the pipeline owns. Called from the shared delete path; idempotent. */
    public void onAssetDeleted(UUID assetId) {
        Optional<VideoRow> row = store.find(assetId);
        if (row.isEmpty()) return;
        store.requestCancel(assetId);
        try {
            for (String k : store.allKeys(assetId)) storage.delete(k);
            for (S3StorageService.StoredObject o : storage.list("videos/" + assetId + "/", 10_000)) storage.delete(o.key());
        } catch (UnsupportedOperationException ignored) {
            // no-op storage backend — nothing to sweep
        } catch (Exception e) {
            log.warn("[VIDEO] file cleanup for {} failed: {}", assetId, e.getMessage());
        }
    }

    public record RenditionView(int rung, String codec, String packaging, int width, int height, long sizeBytes, String url,
                                Double vmafMean, Double vmafP1, boolean noGain, boolean qualityFallback) { }

    /** {@code captions}: WebVTT tracks (language, label, authorized read url) — empty when none were uploaded. Additive. */
    public record StatusView(UUID videoId, String status, boolean playable, int progressPct, Integer etaSeconds, String errorCode,
                             String errorMessage, Integer width, Integer height, Long durationMs, String strategy, String hlsUrl,
                             String posterUrl, String mp4Url, List<RenditionView> renditions,
                             List<VideoCaptionService.CaptionView> captions) {
        public StatusView(UUID videoId, String status, boolean playable, int progressPct, Integer etaSeconds, String errorCode,
                          String errorMessage, Integer width, Integer height, Long durationMs, String strategy, String hlsUrl,
                          String posterUrl, String mp4Url, List<RenditionView> renditions) {
            this(videoId, status, playable, progressPct, etaSeconds, errorCode, errorMessage, width, height, durationMs, strategy, hlsUrl,
                    posterUrl, mp4Url, renditions, List.of());
        }
    }

    /** BF3: caption-aware HLS master (API-served when tracks exist); optional like {@link #captions}. */
    private VideoHlsService hls;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHls(@org.springframework.context.annotation.Lazy VideoHlsService hls) { this.hls = hls; }

    private String hlsUrlOf(VideoRow row, boolean owner) {
        if (row.hlsMasterKey() == null) return null;
        if (hls != null) {
            try { return hls.playbackUrl(row, owner && !gate.isPublic(row.id())); }
            catch (RuntimeException e) { log.debug("[VIDEO] caption-aware HLS url for {} unavailable: {}", row.id(), e.getMessage()); }
        }
        return storage.getPublicUrl(row.hlsMasterKey());
    }

    /** Caption tracks; optional so the service stays constructible without them (tests, older wiring). */
    private VideoCaptionService captions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCaptions(@org.springframework.context.annotation.Lazy VideoCaptionService captions) { this.captions = captions; }

    public StatusView status(UUID viewerId, UUID videoId) {
        VideoRow row = store.find(videoId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", videoId));
        boolean owner = row.ownerId().equals(viewerId);
        if (!owner && !gate.isPublic(videoId)) throw new ResourceNotFoundException("Media", "id", videoId);
        List<RenditionView> rens = new ArrayList<>();
        String best = null; int bestRung = -1;
        for (RenditionRow r : store.renditions(videoId, row.processingVersion())) {
            String url = storage.getPublicUrl(r.storageKey());
            rens.add(new RenditionView(r.rung(), r.codec(), r.packaging(), r.width(), r.height(), r.sizeBytes(), url, r.qualityMean(), r.qualityP1(), r.noGain(), r.qualityFallback()));
            if (r.packaging().equals("mp4") && !r.codec().equals("av1") && r.rung() > bestRung) { bestRung = r.rung(); best = url; }
        }
        String code = row.errorCode();
        String msg = code == null ? null : safeMessage(code, row);
        return new VideoStatusHolder().of(row, rens, best, code, msg, owner);
    }

    private List<VideoCaptionService.CaptionView> captionsOf(UUID videoId) {
        if (captions == null) return List.of();
        try { return captions.tracks(videoId); } catch (RuntimeException e) { log.debug("[VIDEO] captions of {} unavailable: {}", videoId, e.getMessage()); return List.of(); }
    }

    private String safeMessage(String code, VideoRow row) {
        try { return VideoMessages.text(VideoErrorCode.valueOf(code), "en", limitFor(row.useCase().toLowerCase(Locale.ROOT)), null); }
        catch (IllegalArgumentException e) { return "This video could not be processed."; }
    }

    private final class VideoStatusHolder {
        StatusView of(VideoRow row, List<RenditionView> rens, String mp4, String code, String msg, boolean owner) {
            return new StatusView(row.id(), row.status().name(), row.playableAt() != null || row.status().playableState(), row.progressPct(), row.etaSeconds(),
                    code, msg, row.width(), row.height(), row.durationMs(), row.strategy(),
                    hlsUrlOf(row, owner),
                    row.posterKey() == null ? null : storage.getPublicUrl(row.posterKey()), mp4, rens, captionsOf(row.id()));
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    static String extOf(String fileName, String mime) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) return fileName.substring(dot + 1);
        }
        if (mime == null) return "mp4";
        return switch (mime.toLowerCase(Locale.ROOT)) {
            case "video/quicktime" -> "mov";
            case "video/webm" -> "webm";
            case "video/x-matroska" -> "mkv";
            default -> "mp4";
        };
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }
}
