package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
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
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The image optimization pipeline's front door (Nibras_Image_Optimization_Prompt_Enhanced.md §9).
 *
 * <p>It never blocks an upload and never breaks one: every entry point is best-effort around the existing,
 * synchronous pipeline, which keeps producing the legacy renditions exactly as before. This service adds a
 * second, asynchronous track — keep the original privately, hand the pixels to the worker, record what it
 * returns — behind a feature flag with a shadow mode (§14.3).</p>
 *
 * <ul>
 *   <li>{@link #enrollFromIngest} — the multipart upload path already has the bytes in memory: store the
 *       original privately and enqueue;</li>
 *   <li>{@link #uploadUrl} / {@link #complete} — the direct-to-storage path: the API never buffers the file;</li>
 *   <li>{@link #enqueue} — both lanes, FAST (thumb, medium, large) and ENHANCE (AVIF, small, full, share, @2x).</li>
 * </ul>
 */
@Slf4j
@Service
public class ImageOptimizationService {

    /** Formats the worker can decode (HEIC deliberately absent — see docs/media/IMAGE_OPTIMIZATION.md §HEIC). */
    static final Set<String> ACCEPTED_MIME = Set.of("image/jpeg", "image/png", "image/webp", "image/avif", "image/gif",
            "image/bmp", "image/tiff");

    private final ImageOptimizationProperties props;
    private final ImageStore store;
    private final ImageJobPublisher publisher;
    private final S3StorageService storage;
    private final MediaAssetStatusService assetStatus;
    private final MediaAssetRepository assetRepo;
    private final RateLimiter rateLimiter;
    private final MeterRegistry meters;

    public ImageOptimizationService(ImageOptimizationProperties props, ImageStore store, ImageJobPublisher publisher,
                                    S3StorageService storage, MediaAssetStatusService assetStatus,
                                    MediaAssetRepository assetRepo, RateLimiter rateLimiter, MeterRegistry meters) {
        this.props = props; this.store = store; this.publisher = publisher; this.storage = storage;
        this.assetStatus = assetStatus; this.assetRepo = assetRepo; this.rateLimiter = rateLimiter; this.meters = meters;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  multipart path (the bytes are already here)
    // ═════════════════════════════════════════════════════════════════════════

    /**
     * Called by the legacy ingest after it produced its renditions. Keeps the original privately (rule 1) and queues
     * the worker. Never throws: whatever goes wrong here must not turn a successful upload into a failed one.
     */
    public void enrollFromIngest(UUID assetId, UUID ownerId, byte[] bytes, String mime, String fileName,
                                 MediaSurface surface, MediaTier tier) {
        if (!props.inRollout(ownerId)) return;
        try {
            String sha = sha256(bytes);
            String key = ImageKeys.originalKey(assetId, props.isRetainOriginals() ? sha : "source", extensionOf(fileName, mime), now());
            if (props.isRetainOriginals()) {
                storage.putBytes(bytes, key, mime == null ? "application/octet-stream" : mime);
            }
            create(assetId, ownerId, surface == null ? null : surface.name(), "UPLOAD", key, sha, (long) bytes.length, mime, capOf(tier));
            enqueue(assetId);
            meters.counter("images.enrolled", "path", "multipart", "mode", props.getMode()).increment();
        } catch (Exception e) {
            meters.counter("images.enroll_failed").increment();
            log.warn("[IMAGE] could not enroll {} for optimization (legacy renditions are unaffected): {}", assetId, e.toString());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  direct-to-storage path
    // ═════════════════════════════════════════════════════════════════════════

    public record UploadUrlRequest(String mime, long sizeBytes, String sha256, String surface, String fileName) { }

    public record UploadUrlResponse(UUID imageId, String uploadUrl, String method, Map<String, String> headers,
                                    int expiresInSeconds, long maxBytes, String status) { }

    /**
     * Presigned PUT straight to the private original key (§9.1) — the API never touches the bytes. The MIME is bound
     * into the signature; size and format are re-verified on {@link #complete} and again by the worker, which
     * validates by content, never by what the client said.
     */
    public UploadUrlResponse uploadUrl(UUID ownerId, UploadUrlRequest req, MediaTier tier) {
        if (props.off()) {
            throw new BadRequestException("Image optimization is not enabled.", "IMAGE_PIPELINE_DISABLED");
        }
        String mime = req.mime() == null ? "" : req.mime().toLowerCase(Locale.ROOT).trim();
        if (mime.equals("image/heic") || mime.equals("image/heif")) {
            throw new BadRequestException("HEIC photos must be converted to JPEG before upload.", "IMAGE_HEIC_UNSUPPORTED");
        }
        if (!ACCEPTED_MIME.contains(mime)) {
            throw new BadRequestException("This image format is not supported.", "IMAGE_FORMAT_UNSUPPORTED");
        }
        MediaSurface surface = parseSurface(req.surface());
        long max = surface == MediaSurface.AVATAR ? props.getLimits().getMaxAvatarBytes() : props.getLimits().getMaxUploadBytes();
        if (req.sizeBytes() <= 0 || req.sizeBytes() > max) {
            throw new BadRequestException("Image exceeds the " + (max / 1_048_576) + " MB limit.", "IMAGE_TOO_LARGE");
        }
        rateLimiter.check("image-upload", ownerId, props.getLimits().getUploadsPerUserPerHour(), Duration.ofHours(1));

        MediaAsset asset = assetStatus.createAsset(ownerId, MediaAssetType.IMAGE, MediaStatus.PENDING, req.sha256(),
                req.sizeBytes(), mime, tier == null ? MediaTier.HIGH : tier);
        String key = ImageKeys.originalKey(asset.getId(), "source", extensionOf(req.fileName(), mime),
                asset.getCreatedAt() == null ? now() : asset.getCreatedAt().atZone(ZoneOffset.UTC));
        String url = storage.presignPut(key, mime, props.getPresignMinutes());
        return new UploadUrlResponse(asset.getId(), url, "PUT", Map.of("Content-Type", mime),
                props.getPresignMinutes() * 60, max, "PENDING");
    }

    /** Verifies the object really is there and the declared size, then queues the job. Idempotent. */
    public Status complete(UUID ownerId, UUID imageId) {
        MediaAsset asset = assetRepo.findById(imageId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", imageId));
        if (!asset.getOwnerId().equals(ownerId)) throw new ForbiddenException("Not your image.", "NOT_MEDIA_OWNER");
        var existing = store.find(imageId);
        if (existing.isPresent()) return existing.get().status();      // second call: already queued

        String key = ImageKeys.originalKey(imageId, "source", extensionOf(null, asset.getMime()),
                asset.getCreatedAt() == null ? now() : asset.getCreatedAt().atZone(ZoneOffset.UTC));
        S3StorageService.S3ObjectStream head;
        try {
            head = storage.getObject(key, "bytes=0-0");     // a 1-byte ranged read proves existence and yields the total size
            head.inputStream().close();
        } catch (Exception e) {
            throw new BadRequestException("The upload has not arrived yet.", "IMAGE_UPLOAD_MISSING");
        }
        Long total = head.totalLength() != null ? head.totalLength() : head.contentLength();
        long max = props.getLimits().getMaxUploadBytes();
        if (total != null && (total <= 0 || total > max)) {
            storage.delete(key);
            throw new BadRequestException("Image exceeds the size limit.", "IMAGE_TOO_LARGE");
        }
        assetStatus.markProcessing(imageId);
        create(imageId, ownerId, null, "UPLOAD", key, asset.getContentHash(), total, asset.getMime(), capOf(asset.getRequestedTier()));
        enqueue(imageId);
        meters.counter("images.enrolled", "path", "presigned", "mode", props.getMode()).increment();
        moderationIntake(imageId, ownerId);
        return Status.UPLOADED;
    }

    // ── BF3: a presigned upload must be checked like a multipart one ─────────────────────────────────────────────

    private ak.dev.nibras.app.moderation.workflow.ModerationWorkflowService moderationWorkflow;
    private ak.dev.nibras.app.moderation.safety.SafetyIntake safetyIntake;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setModeration(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.moderation.workflow.ModerationWorkflowService moderationWorkflow,
                              @org.springframework.context.annotation.Lazy ak.dev.nibras.app.moderation.safety.SafetyIntake safetyIntake) {
        this.moderationWorkflow = moderationWorkflow; this.safetyIntake = safetyIntake;
    }

    /**
     * The multipart ingest screens every image and enrols it in the quarantine workflow; the presigned path never
     * passes through that ingest, so without this an image uploaded here could be attached to a post with no scan at
     * all ("no unscanned public files"). Same calls, same surface key as a post image. Never throws.
     */
    void moderationIntake(UUID imageId, UUID ownerId) {
        try {
            if (moderationWorkflow != null) {
                moderationWorkflow.intake(imageId, ownerId, MediaSurface.POST_MEDIA, ak.dev.nibras.app.media.enums.MediaKind.IMAGE, null);
            }
            if (safetyIntake != null) {
                safetyIntake.enroll(imageId, ownerId, MediaSurface.POST_MEDIA, ak.dev.nibras.app.media.enums.MediaKind.IMAGE, null);
            }
        } catch (RuntimeException e) {
            log.warn("[IMAGE] moderation intake of presigned image {} failed (the workflow sweeper re-enrols): {}", imageId, e.toString());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  shared
    // ═════════════════════════════════════════════════════════════════════════

    public void create(UUID id, UUID ownerId, String surface, String source, String key, String sha, Long size, String mime, Integer cap) {
        store.create(id, ownerId, surface, source, key, sha, size, mime, cap, props.getProcessingVersion(), props.configHash(), Status.UPLOADED);
    }

    /** Backfill entry: an existing asset with no retained original — the best legacy rendition is the source. */
    void createLegacy(UUID id, UUID ownerId, String sourceKey, String mime, Long size) {
        create(id, ownerId, null, "LEGACY_RENDITION", sourceKey, null, size, mime, null);
    }

    /** Both lanes. FAST first so the image becomes displayable as early as possible (§9.3). */
    public void enqueue(UUID imageId) {
        var row = store.find(imageId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", imageId));
        for (Lane lane : List.of(Lane.FAST, Lane.ENHANCE)) {
            store.ensureJob(imageId, lane, row.processingVersion(), row.configHash());
            publisher.publish(row, lane, 0);
        }
    }

    /**
     * Start a new processing version for an existing image (backfill, config change). Derived files go to the new
     * versioned path; the original and the old version stay untouched, so switching back is just reading the old one.
     */
    public boolean reprocess(UUID imageId) {
        var row = store.find(imageId).orElse(null);
        if (row == null) return false;
        int version = props.getProcessingVersion();
        String hash = props.configHash();
        if (row.processingVersion() == version && row.configHash().equals(hash) && row.status() == Status.READY) return false;
        store.bumpVersion(imageId, version, hash);
        enqueue(imageId);
        return true;
    }

    private static Integer capOf(MediaTier tier) {
        // HIGH is "no client cap": the pipeline's own 2048 px ceiling applies. Lower tiers clamp every variant.
        return tier == null || tier == MediaTier.HIGH ? null : tier.imageLongEdge();
    }

    private static MediaSurface parseSurface(String s) {
        if (s == null || s.isBlank()) return MediaSurface.POST_MEDIA;
        try { return MediaSurface.valueOf(s.trim().toUpperCase(Locale.ROOT).replace('-', '_')); }
        catch (IllegalArgumentException e) { return MediaSurface.POST_MEDIA; }
    }

    private static ZonedDateTime now() { return ZonedDateTime.now(ZoneOffset.UTC); }

    static String extensionOf(String fileName, String mime) {
        if (fileName != null && fileName.lastIndexOf('.') > 0) {
            String e = fileName.substring(fileName.lastIndexOf('.') + 1);
            if (!e.isBlank() && e.length() <= 5) return e;
        }
        if (mime == null) return "bin";
        return switch (mime.toLowerCase(Locale.ROOT)) {
            case "image/jpeg" -> "jpg"; case "image/png" -> "png"; case "image/webp" -> "webp";
            case "image/avif" -> "avif"; case "image/gif" -> "gif"; case "image/bmp" -> "bmp"; case "image/tiff" -> "tif";
            default -> "bin";
        };
    }

    static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
