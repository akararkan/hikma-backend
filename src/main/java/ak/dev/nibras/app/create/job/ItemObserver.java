package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.Observation;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.media.video.VideoService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Looks at what the REAL media pipelines say about one item of a job and turns it into the job's item vocabulary
 * (PENDING, UPLOADING, UPLOADED, PROCESSING, READY, FAILED, REJECTED). Nothing here is invented: bytes are "confirmed" only
 * when the server has them (upload-session chunks, or the asset past its upload), and an item is READY only when the same
 * resolver the post/story creation uses can hand out its URL.
 *
 * <p>Pipelines that are switched off (video, image, moderation workflow) simply are not consulted; the asset row is then
 * authoritative, exactly as for a legacy upload.</p>
 */
@Slf4j
@Component
public class ItemObserver {

    private final MediaAssetRepository assets;
    private final PostMediaResolver resolver;
    private final ObjectProvider<UploadSessionService> sessions;
    private final ObjectProvider<VideoService> video;
    private final ObjectProvider<MediaModerationStore> moderation;

    public ItemObserver(MediaAssetRepository assets, PostMediaResolver resolver, ObjectProvider<UploadSessionService> sessions,
                        ObjectProvider<VideoService> video, ObjectProvider<MediaModerationStore> moderation) {
        this.assets = assets; this.resolver = resolver; this.sessions = sessions; this.video = video; this.moderation = moderation;
    }

    public Observation observe(UUID ownerId, ItemRow item) {
        UUID assetId = item.assetId();
        if (assetId == null) return observeSession(ownerId, item);

        Optional<MediaAsset> found = assets.findById(assetId);
        if (found.isEmpty()) return Observation.of(PublishJobModel.I_UPLOADING);
        MediaAsset a = found.get();
        if (!ownerId.equals(a.getOwnerId())) return Observation.failed("MEDIA_NOT_FOUND");

        Long total = a.getOriginalBytes() != null && a.getOriginalBytes() > 0 ? a.getOriginalBytes() : item.bytesTotal();
        Integer w = a.getWidth(), h = a.getHeight(), d = a.getDurationMs();

        switch (a.getStatus()) {
            case PENDING, UPLOADING -> {
                return new Observation(PublishJobModel.I_UPLOADING, null, w, h, d, total, null);
            }
            case FAILED_MODERATION -> { return Observation.rejected(); }
            case FAILED_VALIDATION -> { return Observation.failed(classify(a.getErrorMessage(), item.video())); }
            case FAILED_PROCESSING -> { return Observation.failed("PROCESSING_FAILED"); }
            default -> { /* PROCESSING or READY: look further */ }
        }

        // The upload itself is acknowledged from here on.
        Long confirmed = total;

        Observation fromVideo = videoState(ownerId, assetId, item, total);
        if (fromVideo != null && !PublishJobModel.I_READY.equals(fromVideo.state())) return fromVideo;

        if (isModerationRejected(assetId)) return Observation.rejected();

        try {
            resolver.resolve(ownerId, List.of(assetId.toString()));
            return new Observation(PublishJobModel.I_READY, null, w, h, d, total, confirmed);
        } catch (BadRequestException e) {
            return switch (String.valueOf(e.getErrorCode())) {
                case "MEDIA_NOT_READY" -> new Observation(PublishJobModel.I_PROCESSING, null, w, h, d, total, confirmed);
                case "IMAGE_PIPELINE_NOT_ACTIVE" -> Observation.failed("UPLOAD_FAILED");
                case "MEDIA_NOT_FOUND", "INVALID_MEDIA_ID" -> Observation.failed("MEDIA_NOT_FOUND");
                case "MEDIA_KIND_NOT_ALLOWED" -> Observation.failed("UNSUPPORTED_FORMAT");
                default -> new Observation(PublishJobModel.I_PROCESSING, null, w, h, d, total, confirmed);
            };
        } catch (AppException e) {
            return new Observation(PublishJobModel.I_PROCESSING, null, w, h, d, total, confirmed);
        } catch (RuntimeException e) {
            log.debug("[CREATE] observe {} skipped: {}", assetId, e.getMessage());
            return new Observation(PublishJobModel.I_PROCESSING, null, w, h, d, total, confirmed);
        }
    }

    /** An item with no asset yet: a resumable chunk session is the only thing the server can see. */
    private Observation observeSession(UUID ownerId, ItemRow item) {
        UUID sessionId = item.uploadSessionId();
        if (sessionId == null) return Observation.of(PublishJobModel.I_PENDING);
        UploadSessionService svc = sessions.getIfAvailable();
        if (svc == null) return Observation.of(PublishJobModel.I_UPLOADING);
        try {
            var st = svc.status(ownerId, sessionId);
            long confirmed = Math.min(item.bytesTotal() == null ? Long.MAX_VALUE : item.bytesTotal(),
                    (long) st.receivedChunks().size() * st.chunkBytes());
            return new Observation(PublishJobModel.I_UPLOADING, null, null, null, null, null, confirmed);
        } catch (RuntimeException gone) {
            // The session is closed (complete() cleans it up) or expired: the client now attaches the asset id.
            return Observation.of(PublishJobModel.I_UPLOADING);
        }
    }

    /** null when the video pipeline does not own this asset. */
    private Observation videoState(UUID ownerId, UUID assetId, ItemRow item, Long total) {
        VideoService v = video.getIfAvailable();
        if (v == null || !item.video()) return null;
        try {
            if (!v.owns(assetId)) return null;
            var st = v.status(ownerId, assetId);
            String s = String.valueOf(st.status());
            Integer dur = st.durationMs() == null ? null : Math.toIntExact(Math.min(Integer.MAX_VALUE, st.durationMs()));
            if (st.playable()) return new Observation(PublishJobModel.I_READY, null, st.width(), st.height(), dur, total, total);
            return switch (s) {
                case "PENDING_UPLOAD" -> new Observation(PublishJobModel.I_UPLOADING, null, null, null, null, total, null);
                case "REJECTED" -> Observation.failed(videoFailCode(st.errorCode()));
                case "FAILED" -> Observation.failed("PROCESSING_FAILED");
                default -> new Observation(PublishJobModel.I_PROCESSING, null, st.width(), st.height(), dur, total, total);
            };
        } catch (RuntimeException e) {
            log.debug("[CREATE] video state of {} skipped: {}", assetId, e.getMessage());
            return null;
        }
    }

    private boolean isModerationRejected(UUID assetId) {
        MediaModerationStore store = moderation.getIfAvailable();
        if (store == null) return false;
        try {
            return store.blockInfo(assetId).map(b -> "REJECTED".equals(b.state())).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── classification (pure) ─────────────────────────────────────────────────

    static String videoFailCode(String errorCode) {
        if (errorCode == null) return "PROCESSING_FAILED";
        return switch (errorCode) {
            case "VIDEO_TOO_LARGE", "SIZE_MISMATCH" -> "VIDEO_TOO_LARGE";
            case "UNSUPPORTED_FORMAT" -> "UNSUPPORTED_FORMAT";
            case "INVALID_VIDEO", "DURATION_TOO_LONG" -> "CORRUPT_FILE";
            default -> "PROCESSING_FAILED";
        };
    }

    static String classify(String message, boolean video) {
        String m = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (m.contains("too large") || m.contains("limit") || m.contains("size")) return video ? "VIDEO_TOO_LARGE" : "UNSUPPORTED_FORMAT";
        if (m.contains("unsupported") || m.contains("format") || m.contains("codec") || m.contains("heic") || m.contains("signature")) return "UNSUPPORTED_FORMAT";
        return "CORRUPT_FILE";
    }
}
