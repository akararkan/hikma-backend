package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.RenditionLabels;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Opens the stored bytes of an asset for the malware step. Bytes only ever come from OUR storage, never from a URL a
 * user supplied. Order: the stored original (a re-encoded image cannot carry what an upload could), then the private
 * raw upload of the presigned flow, then (BF3) the private original of a presigned optimized image, then the largest rendition. Nothing found = "not ready yet" — the caller retries.
 */
@Component
public class WorkflowSourceReader {

    private final MediaRenditionRepository renditions;
    private final S3StorageService storage;

    public WorkflowSourceReader(MediaRenditionRepository renditions, S3StorageService storage) {
        this.renditions = renditions;
        this.storage = storage;
    }

    private ak.dev.nibras.app.media.image.ImageStore images;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImages(ak.dev.nibras.app.media.image.ImageStore images) { this.images = images; }

    public record Source(InputStream in, String key) {}

    public Optional<Source> open(UUID assetId) {
        List<MediaRendition> all = renditions.findByIdMediaId(assetId);
        Optional<MediaRendition> original = all.stream().filter(r -> RenditionLabels.ORIGINAL.equals(r.getId().getLabel()) && r.getObjectKey() != null).findFirst();
        if (original.isPresent()) return tryOpen(original.get().getObjectKey());
        Optional<Source> raw = tryOpen("raw/" + assetId);
        if (raw.isPresent()) return raw;
        // BF3: an image uploaded through the presigned optimization API keeps its private original in media_images.
        if (images != null) {
            try {
                Optional<String> key = images.find(assetId).map(ak.dev.nibras.app.media.image.ImageStore.ImageRow::originalKey);
                if (key.isPresent()) {
                    Optional<Source> o = tryOpen(key.get());
                    if (o.isPresent()) return o;
                }
            } catch (RuntimeException ignored) { /* fall through to the renditions */ }
        }
        return all.stream().filter(r -> r.getObjectKey() != null && !r.getObjectKey().endsWith(".m3u8") && !r.getObjectKey().endsWith(".m4s"))
                .max(Comparator.comparingLong(r -> r.getBytes() == null ? 0 : r.getBytes()))
                .flatMap(r -> tryOpen(r.getObjectKey()));
    }

    private Optional<Source> tryOpen(String key) {
        try {
            return Optional.of(new Source(storage.getObject(key).inputStream(), key));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
