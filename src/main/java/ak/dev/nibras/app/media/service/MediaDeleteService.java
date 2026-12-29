package ak.dev.nibras.app.media.service;

import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * Full asset removal — objects then rows — shared by the async delete worker
 * and the owner-facing DELETE endpoint.
 *
 * <p>Dedup safety (media-storage.md leak L3, previously a live bug): reference
 * rows ({@code storedBytes == 0}) and assets whose content hash another asset
 * still uses keep their <b>objects</b> — only the rows die. An orphaned object
 * is cheap and reconcilable; a dangling reference is a correctness bug.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaDeleteService {

    private final MediaAssetRepository assetRepo;
    private final MediaRenditionRepository renditionRepo;
    private final MediaAssetStatusService statusService;
    private final S3StorageService storage;
    /** The image optimizer's own rows: derived files under images/ and the private original. */
    private final ak.dev.nibras.app.media.image.ImageStore imageStore;
    /** The video pipeline's rows and files (cancels a running encode, removes originals/ and videos/). */
    private final ak.dev.nibras.app.media.video.VideoService videoPipeline;
    /** Objects sealed under quarantine/ (BUCKET-mode CDN) must go too. Optional: absent in hand-built tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.workflow.QuarantineVault quarantineVault;

    /** Delete an asset's objects (when safe) and all its rows. Idempotent. */
    public void deleteAssetNow(UUID assetId) {
        MediaAsset asset = assetRepo.findById(assetId).orElse(null);
        if (asset == null) return;

        boolean sharesObjects = isReferenceRow(asset) || hasDedupSiblings(asset);
        List<MediaRendition> renditions = renditionRepo.findByIdMediaId(assetId);

        if (!sharesObjects) {
            for (MediaRendition r : renditions) {
                storage.delete(r.getObjectKey());   // impl swallows storage failures
            }
            storage.delete("raw/" + assetId);
            videoPipeline.onAssetDeleted(assetId);
            try {
                for (String k : imageStore.allKeys(assetId)) storage.delete(k);
            } catch (Exception e) {
                log.warn("[MEDIA-DELETE] optimized-image cleanup for {} failed: {}", assetId, e.getMessage());
            }
            // Prefix sweep catches objects a crashed run left behind without rows.
            try {
                for (S3StorageService.StoredObject obj : storage.list("media/" + assetId + "/", 1000)) {
                    storage.delete(obj.key());
                }
            } catch (UnsupportedOperationException ignored) {
                // No-op storage backend — nothing listed, nothing to sweep.
            } catch (Exception listEx) {
                log.warn("[MEDIA-DELETE] prefix sweep for {} failed: {}", assetId, listEx.getMessage());
            }
        }
        if (!sharesObjects && quarantineVault != null) quarantineVault.purge(assetId);
        statusService.deleteAssetRows(assetId);
        log.info("[MEDIA-DELETE] asset {} removed (objectsDeleted={})", assetId, !sharesObjects);
    }

    /** Delete one pre-pipeline object key verbatim. */
    public void deleteLegacyKey(String key) {
        if (key == null || key.isBlank()) return;
        storage.delete(key);
    }

    private static boolean isReferenceRow(MediaAsset asset) {
        return asset.getStoredBytes() != null && asset.getStoredBytes() == 0L
                && asset.getContentHash() != null;
    }

    private boolean hasDedupSiblings(MediaAsset asset) {
        return asset.getContentHash() != null
                && assetRepo.countByContentHashAndIdNot(asset.getContentHash(), asset.getId()) > 0;
    }
}
