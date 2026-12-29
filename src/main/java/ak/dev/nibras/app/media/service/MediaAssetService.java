package ak.dev.nibras.app.media.service;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.MediaMessages;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.dto.MediaDtos.*;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaTier;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Orchestrates the upload lifecycle (spec §20.4): upload-intent (validate + dedup
 * + presigned PUT), complete (flip PROCESSING + enqueue), read status, and
 * delete. The heavy transcode runs in {@code MediaProcessWorker} behind the
 * {@code irc.queue.media.process} queue — bytes never transit this service.
 *
 * <p>Raw uploads land at a deterministic {@code raw/{assetId}} key (7-day
 * retention, §20.6); renditions are produced under {@code media/{assetId}/…}.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaAssetService {

    private static final int PRESIGN_MINUTES = 30;

    private final MediaAssetRepository assetRepo;
    private final MediaRenditionRepository renditionRepo;
    private final ak.dev.nibras.app.media.event.MediaEventPublisher eventPublisher;
    private final MediaDeleteService deleteService;
    private final S3StorageService storage;
    private final MediaProperties props;
    private final MediaQuotaService quotaService;
    /** The 30 MiB video rule and the quality-first pipeline (takes over the presigned flow in ACTIVE mode). */
    private final ak.dev.nibras.app.media.video.VideoService videoPipeline;
    /** Quarantine workflow: the uploaded file is private until scanned (ENFORCE). Never throws. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.workflow.ModerationWorkflowService moderationWorkflow;

    // ── Upload intent ────────────────────────────────────────────────────────

    @Transactional
    public UploadIntentResponse uploadIntent(UUID ownerId, UploadIntentRequest req, MediaTier tier) {
        MediaAssetType type = MediaAssetType.parse(req.type(), MediaAssetType.IMAGE);

        // Validate declared size against the type cap (§20.2). Magic-byte / ffprobe
        // validation happens in the worker before any decode (§20.8).
        // Video: the 30 MiB rule first, with the contract error (413 VIDEO_TOO_LARGE) — nothing is stored or queued above it.
        if (type.isVideo()) videoPipeline.assertDeclaredWithinLimit(ownerId, "post", req.sizeBytes());
        long cap = type.isVideo() ? props.getLimits().getVideoMaxBytes()
                                  : props.getLimits().getImageMaxBytes();
        if (req.sizeBytes() > cap) {
            throw new BadRequestException(
                    MediaMessages.MEDIA_TOO_LARGE_MSG.formatted(type, cap),
                    MediaMessages.MEDIA_TOO_LARGE);
        }

        // Per-role daily quota (§8) — checked before dedup so a capped user
        // can't keep minting reference rows either.
        quotaService.enforce(ownerId, req.sizeBytes());

        // Dedup (§20.5): a duplicate upload reuses existing renditions and only
        // creates a new reference row — no re-encode, no extra storage.
        if (req.sha256() != null && !req.sha256().isBlank()) {
            var existing = assetRepo.findFirstByContentHashAndStatus(req.sha256(), MediaStatus.READY);
            if (existing.isPresent()) {
                MediaAsset ref = dedupReference(ownerId, existing.get(), tier);
                return new UploadIntentResponse(ref.getId(), null, true, ref.getStatus().name());
            }
        }

        // ACTIVE: the quality-first pipeline owns the upload — private original, exact-length presign, same response shape.
        if (type.isVideo() && videoPipeline.takesOver(ownerId)) {
            var r = videoPipeline.uploadUrl(ownerId, new ak.dev.nibras.app.media.video.VideoService.UploadUrlRequest(
                    req.mime(), req.sizeBytes(), req.sha256(), null, "post", null, req.type()), tier);
            return new UploadIntentResponse(r.videoId(), r.uploadUrl(), false, r.status());
        }

        MediaAsset asset = assetRepo.save(MediaAsset.builder()
                .ownerId(ownerId)
                .type(type)
                .status(MediaStatus.PENDING)
                .contentHash(req.sha256())
                .originalBytes(req.sizeBytes())
                .requestedTier(tier == null ? MediaTier.HIGH : tier)
                .mime(req.mime())
                .build());

        String rawKey = rawKey(asset.getId());
        String presignedPutUrl;
        try {
            presignedPutUrl = storage.presignPut(rawKey, req.mime(), PRESIGN_MINUTES);
        } catch (UnsupportedOperationException ex) {
            // No-op storage (unconfigured) — surface a clear error.
            throw new BadRequestException(
                    MediaMessages.STORAGE_UNAVAILABLE_MSG, MediaMessages.STORAGE_UNAVAILABLE);
        }
        return new UploadIntentResponse(asset.getId(), presignedPutUrl, false, asset.getStatus().name());
    }

    /** Create a new asset row that references an already-processed one's renditions.
     *  Public: the ingest facade dedups interception uploads through the same path. */
    @Transactional
    public MediaAsset dedupReference(UUID ownerId, MediaAsset src, MediaTier tier) {
        MediaAsset ref = assetRepo.save(MediaAsset.builder()
                .ownerId(ownerId)
                .type(src.getType())
                .status(MediaStatus.READY)
                .contentHash(src.getContentHash())
                .originalBytes(src.getOriginalBytes())
                .storedBytes(0L)                    // shared bytes — not double-counted for the referrer
                .width(src.getWidth())
                .height(src.getHeight())
                .durationMs(src.getDurationMs())
                .blurhash(src.getBlurhash())
                .requestedTier(tier == null ? src.getRequestedTier() : tier)
                .mime(src.getMime())
                .build());
        List<MediaRendition> copies = new ArrayList<>();
        for (MediaRendition r : renditionRepo.findByIdMediaId(src.getId())) {
            copies.add(MediaRendition.builder()
                    .id(new MediaRendition.MediaRenditionId(ref.getId(), r.getId().getLabel()))
                    .objectKey(r.getObjectKey())
                    .url(r.getUrl())
                    .bytes(r.getBytes())
                    .width(r.getWidth())
                    .height(r.getHeight())
                    .mime(r.getMime())
                    .build());
        }
        renditionRepo.saveAll(copies);
        return ref;
    }

    // ── Complete → process ───────────────────────────────────────────────────

    @Transactional
    public void complete(UUID ownerId, UUID assetId) {
        MediaAsset asset = owned(ownerId, assetId);
        enrolInQuarantine(asset);
        if (videoPipeline.owns(assetId)) {            // created by the new pipeline's presign: it verifies the ACTUAL size
            videoPipeline.complete(ownerId, assetId);
            return;
        }
        if (asset.getType().isVideo() && asset.getStatus() == MediaStatus.PENDING) {
            videoPipeline.verifyLegacyUpload(ownerId, assetId, rawKey(assetId));   // 413 + object deleted when oversize
        }
        if (asset.getStatus() != MediaStatus.PENDING) {
            return; // idempotent — already uploading/processing/ready
        }
        asset.setStatus(MediaStatus.PROCESSING);
        assetRepo.save(asset);
        // The worker downloads raw/{assetId} itself — a 512 MB video never
        // transits the API thread. A missing raw upload is the worker's
        // FAILED_VALIDATION, surfaced on the status poll. Publish is
        // afterCommit, so the message can't beat this row's commit.
        eventPublisher.publishProcessRequested(assetId, "complete");
    }

    /** Presigned flow: the bytes are now in storage (raw/…, private) — register the asset for scanning before anything else happens. */
    private void enrolInQuarantine(MediaAsset asset) {
        if (moderationWorkflow == null || asset == null || asset.getType() == null) return;
        ak.dev.nibras.app.media.enums.MediaKind kind = switch (asset.getType()) {
            case IMAGE -> ak.dev.nibras.app.media.enums.MediaKind.IMAGE;
            case AUDIO -> ak.dev.nibras.app.media.enums.MediaKind.AUDIO;
            case DOCUMENT -> ak.dev.nibras.app.media.enums.MediaKind.FILE;
            default -> ak.dev.nibras.app.media.enums.MediaKind.VIDEO;
        };
        moderationWorkflow.intake(asset.getId(), asset.getOwnerId(), ak.dev.nibras.app.media.enums.MediaSurface.POST_MEDIA, kind, null);
    }

    // ── Read status ──────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public MediaStatusResponse get(UUID ownerId, UUID assetId) {
        MediaAsset asset = owned(ownerId, assetId);
        return MediaStatusResponse.of(asset, renditionRepo.findByIdMediaId(assetId));
    }

    // ── Delete ───────────────────────────────────────────────────────────────

    public void delete(UUID ownerId, UUID assetId) {
        owned(ownerId, assetId);   // 404/403 before anything is touched
        // Dedup-safe shared path: objects are kept when reference rows or hash
        // siblings still point at them (media-storage.md leak L3, fixed).
        deleteService.deleteAssetNow(assetId);
    }

    // ── internals ──────────────────────────────────────────────────────────────

    private MediaAsset owned(UUID ownerId, UUID assetId) {
        MediaAsset asset = assetRepo.findById(assetId)
                .orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
        if (!asset.getOwnerId().equals(ownerId)) {
            throw new ForbiddenException(MediaMessages.NOT_MEDIA_OWNER_MSG,
                    MediaMessages.NOT_MEDIA_OWNER);
        }
        return asset;
    }

    private String rawKey(UUID assetId) {
        return "raw/" + assetId;
    }
}
