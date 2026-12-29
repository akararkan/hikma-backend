package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.enums.RenditionLabels;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.image.ImageOptimizationService;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.service.MediaAssetStatusService;
import ak.dev.nibras.app.media.service.MediaReadyDispatcher;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * ACTIVE mode only: makes what the new pipeline produced visible through the platform's existing media model, so every
 * client — old or new — plays it without a change. It writes {@code media_renditions} rows with the SAME labels the legacy
 * ladder uses ({@code 720p}, {@code 480p}…, {@code hls}, {@code poster}) and flips the asset to READY, then lets the
 * surfaces that were waiting on it know ({@link MediaReadyDispatcher}). The legacy ladder is skipped for takeover assets, so
 * the labels never collide.
 *
 * <p>The exposure gate is asked first: a video the moderation layer is holding back is not published.</p>
 */
@Slf4j
@Component
public class VideoBridge {

    private final VideoProperties props;
    private final VideoStore store;
    private final VideoExposureGate gate;
    private final S3StorageService storage;
    private final MediaAssetStatusService assetStatus;
    private final MediaReadyDispatcher readyDispatcher;
    private final ImageOptimizationProperties imageProps;
    private final ImageOptimizationService imageService;
    private final MediaRenditionRepository renditionRepo;

    public VideoBridge(VideoProperties props, VideoStore store, VideoExposureGate gate, S3StorageService storage,
                       MediaAssetStatusService assetStatus, MediaReadyDispatcher readyDispatcher,
                       ImageOptimizationProperties imageProps, ImageOptimizationService imageService,
                       MediaRenditionRepository renditionRepo) {
        this.props = props; this.store = store; this.gate = gate; this.storage = storage; this.assetStatus = assetStatus;
        this.readyDispatcher = readyDispatcher; this.imageProps = imageProps; this.imageService = imageService; this.renditionRepo = renditionRepo;
    }

    /** Whether a given row's results are served to clients (ACTIVE, in the rollout, and the gate agrees). */
    public boolean serves(VideoRow row) {
        return props.active() && row.assetId() != null && props.inRollout(row.ownerId()) && gate.isPublic(row.id());
    }

    /** Publishes the renditions so far into the legacy model. Idempotent: rows are upserted by (asset, label). */
    public void expose(VideoRow row, boolean finalPass) {
        if (!serves(row)) return;
        try {
            UUID asset = row.assetId();
            List<RenditionRow> rows = store.renditions(row.id(), row.processingVersion());
            long stored = 0;
            Integer width = null, height = null;
            List<MediaRendition> out = new ArrayList<>();
            for (RenditionRow r : rows) {
                if (r.packaging().equals("mp4") && !r.codec().equals("av1")) {
                    out.add(rendition(asset, label(r.rung()), r.storageKey(), r.sizeBytes(), r.width(), r.height(), "video/mp4"));
                    stored += r.sizeBytes();
                    if (width == null || r.width() * r.height() > width * height) { width = r.width(); height = r.height(); }
                }
            }
            VideoRow fresh = store.find(row.id()).orElse(row);
            if (fresh.hlsMasterKey() != null) out.add(hlsRendition(asset, fresh));
            if (fresh.posterKey() != null) out.add(rendition(asset, RenditionLabels.POSTER, fresh.posterKey(), 0, null, null, "image/jpeg"));
            for (MediaRendition m : out) assetStatus.saveRendition(m);
            if (!out.isEmpty()) {
                assetStatus.markReady(asset, stored, width, height, fresh.durationMs() == null ? null : (int) Math.min(Integer.MAX_VALUE, fresh.durationMs()), null);
                if (!finalPass) readyDispatcher.dispatch(asset);
                if (finalPass && props.isRemovePublicOriginal()) removePublicOriginal(asset);
            }
        } catch (Exception e) {
            log.warn("[VIDEO] could not expose {} to the legacy media model (new tables are intact): {}", row.id(), e.toString());
        }
    }

    /** Spec rule 2: the original is never served. The legacy ingest published a copy; once real renditions exist it goes. */
    private void removePublicOriginal(UUID asset) {
        try {
            var id = new MediaRendition.MediaRenditionId(asset, RenditionLabels.ORIGINAL);
            renditionRepo.findById(id).ifPresent(r -> {
                storage.delete(r.getObjectKey());
                renditionRepo.delete(r);
                log.info("[VIDEO] removed the legacy public original of {} ({})", asset, r.getObjectKey());
            });
        } catch (Exception e) {
            log.warn("[VIDEO] could not remove the legacy public original of {}: {}", asset, e.toString());
        }
    }

    /** A takeover upload that the pipeline rejected must not stay "processing" forever in the legacy model. */
    public void failAsset(VideoRow row, String message) {
        if (!(props.active() && row.assetId() != null && props.inRollout(row.ownerId()))) return;
        try { assetStatus.markFailed(row.assetId(), MediaStatus.FAILED_VALIDATION, message); }
        catch (Exception e) { log.warn("[VIDEO] could not fail the asset {}: {}", row.assetId(), e.toString()); }
    }

    // ── BF3: captions in the legacy model ───────────────────────────────────────

    private VideoHlsService hls;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setHls(@org.springframework.context.annotation.Lazy VideoHlsService hls) { this.hls = hls; }

    /** The HLS rendition posts carry: the API-served, caption-aware master when the video has tracks, else the stored one. */
    private MediaRendition hlsRendition(UUID asset, VideoRow row) {
        MediaRendition r = rendition(asset, RenditionLabels.HLS, row.hlsMasterKey(), 0, null, null, "application/vnd.apple.mpegurl");
        if (hls != null) {
            try { r.setUrl(hls.playbackUrl(row, false)); }
            catch (RuntimeException e) { log.debug("[VIDEO] caption-aware HLS url for {} unavailable: {}", row.id(), e.getMessage()); }
        }
        return r;
    }

    /** A caption track was added or removed: re-point the legacy HLS rendition (idempotent upsert). */
    public void refreshHls(UUID videoId) {
        try {
            VideoRow row = store.find(videoId).orElse(null);
            if (row == null || row.hlsMasterKey() == null || !serves(row)) return;
            assetStatus.saveRendition(hlsRendition(row.assetId(), row));
        } catch (Exception e) {
            log.warn("[VIDEO] could not refresh the HLS rendition of {}: {}", videoId, e.toString());
        }
    }

    /** Rung id → legacy label ("1080p", "720p", …); non-ladder sizes use the same {@code {n}p} shape. */
    static String label(int rung) { return rung + "p"; }

    private MediaRendition rendition(UUID asset, String label, String key, long bytes, Integer w, Integer h, String mime) {
        return MediaRendition.builder()
                .id(new MediaRendition.MediaRenditionId(asset, label))
                .objectKey(key).url(storage.getPublicUrl(key)).bytes(bytes).width(w).height(h).mime(mime).build();
    }

    /**
     * Hands the chosen poster frame to the image-optimization pipeline (spec §9): the poster becomes its own image asset
     * and gets AVIF/WebP/JPEG variants, a placeholder and dimensions from that pipeline. A no-op when that pipeline is off.
     * @return the poster's image asset id, or null
     */
    public UUID handOffPoster(VideoRow row, byte[] jpeg) {
        if (imageProps.off() || row.assetId() == null) return null;
        try {
            var asset = assetStatus.createAsset(row.ownerId(), MediaAssetType.IMAGE, MediaStatus.PROCESSING, null, (long) jpeg.length, "image/jpeg", MediaTier.HIGH);
            imageService.enrollFromIngest(asset.getId(), row.ownerId(), jpeg, "image/jpeg", "poster.jpg", surface(row), MediaTier.HIGH);
            return asset.getId();
        } catch (Exception e) {
            log.warn("[VIDEO] poster hand-off to the image pipeline failed for {}: {}", row.id(), e.toString());
            return null;
        }
    }

    private static MediaSurface surface(VideoRow row) {
        try { return row.surface() == null ? MediaSurface.POST_MEDIA : MediaSurface.valueOf(row.surface()); }
        catch (IllegalArgumentException e) { return MediaSurface.POST_MEDIA; }
    }
}
