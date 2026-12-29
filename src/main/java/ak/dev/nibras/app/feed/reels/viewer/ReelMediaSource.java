package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.RenditionLabels;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.video.RenditionRow;
import ak.dev.nibras.app.media.video.VideoStore;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Finds the best progressive MP4 of a video asset and copies it into a work directory, for the jobs that need real
 * pixels (watermarked download, remix). Never an HLS playlist, never a public URL fetch: storage keys only.
 *
 * <p>Order: the new pipeline's H.264 MP4 rungs (highest ≤ 1080), then the legacy ladder (1080p → 720p → 480p → 360p),
 * then the stored original.</p>
 */
@Component
public class ReelMediaSource {

    /** Longest edge of a source we will process (download/remix are phone-sized). */
    static final int MAX_RUNG = 1080;
    private static final List<String> LEGACY_ORDER = List.of(RenditionLabels.P1080, RenditionLabels.P720, RenditionLabels.P480,
            RenditionLabels.P360, RenditionLabels.ORIGINAL);

    private final ObjectProvider<VideoStore> videos;
    private final ObjectProvider<MediaRenditionRepository> renditions;
    private final ObjectProvider<S3StorageService> storage;

    public ReelMediaSource(ObjectProvider<VideoStore> videos, ObjectProvider<MediaRenditionRepository> renditions,
                           ObjectProvider<S3StorageService> storage) {
        this.videos = videos; this.renditions = renditions; this.storage = storage;
    }

    /** The storage key of the best progressive MP4, or empty when the asset has none yet. */
    public Optional<String> bestKey(UUID assetId) {
        if (assetId == null) return Optional.empty();
        VideoStore vs = videos.getIfAvailable();
        if (vs != null) {
            var row = vs.find(assetId).orElse(null);
            if (row != null) {
                Optional<String> k = pickNew(vs.renditions(assetId, row.processingVersion()));
                if (k.isPresent()) return k;
            }
        }
        MediaRenditionRepository repo = renditions.getIfAvailable();
        if (repo != null) {
            Map<String, String> byLabel = new HashMap<>();
            for (MediaRendition r : repo.findByIdMediaId(assetId)) {
                if (r.getId() != null && r.getObjectKey() != null) byLabel.put(r.getId().getLabel(), r.getObjectKey());
            }
            for (String l : LEGACY_ORDER) if (byLabel.containsKey(l)) return Optional.of(byLabel.get(l));
        }
        return Optional.empty();
    }

    static Optional<String> pickNew(List<RenditionRow> rows) {
        if (rows == null) return Optional.empty();
        return rows.stream()
                .filter(r -> r.storageKey() != null && "mp4".equalsIgnoreCase(r.packaging()) && !"av1".equalsIgnoreCase(r.codec()))
                .filter(r -> r.rung() <= MAX_RUNG)
                .max(Comparator.comparingInt(RenditionRow::rung))
                .map(RenditionRow::storageKey);
    }

    /** Copies the object to {@code dir/name}; throws when storage is unavailable or the object is missing. */
    public Path fetch(String key, Path dir, String name) throws java.io.IOException {
        S3StorageService s3 = storage.getIfAvailable();
        if (s3 == null) throw new java.io.IOException("storage unavailable");
        Path out = dir.resolve(name);
        try (InputStream in = s3.getObject(key).inputStream()) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }
}
