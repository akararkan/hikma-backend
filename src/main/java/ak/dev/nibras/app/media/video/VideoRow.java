package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Status;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One {@code media_videos} row. */
public record VideoRow(UUID id, UUID assetId, UUID ownerId, String useCase, String surface, String source,
                       String originalKey, String originalSha256, Long declaredSizeBytes, Long originalSizeBytes,
                       String originalMime, Long durationMs, Integer width, Integer height, String strategy,
                       Status status, int processingVersion, String configHash, String errorCode, String errorMessage,
                       int attempts, int progressPct, Integer etaSeconds, boolean cancelRequested,
                       OffsetDateTime playableAt, String posterKey, String hlsMasterKey, long viewCount,
                       OffsetDateTime createdAt, OffsetDateTime processedAt, Long targetSizeBytes) { }
