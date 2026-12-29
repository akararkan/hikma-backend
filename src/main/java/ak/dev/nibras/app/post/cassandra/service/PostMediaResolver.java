package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Turns the {@code mediaIds} of a JSON post (files already uploaded through the
 * media pipeline) into what a post stores: the URL and kind of each file, and
 * the poster of the first video. The URLs are never taken from the client.
 */
@Component
@RequiredArgsConstructor
public class PostMediaResolver {

    /** Same ceiling as a multipart post. */
    static final int MAX_MEDIA = 10;

    private final MediaAssetRepository assets;
    private final MediaVariantHydrator variants;

    public record Resolved(List<String> urls, List<String> types, List<String> ids, String thumbnailUrl) { }

    /** BF3: images uploaded through the presigned optimization API (optional so the resolver works without that pipeline). */
    private ak.dev.nibras.app.media.image.ImageStore imageStore;
    private ak.dev.nibras.app.media.image.ImageOptimizationProperties imageProps;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImagePipeline(ak.dev.nibras.app.media.image.ImageStore imageStore,
                                 ak.dev.nibras.app.media.image.ImageOptimizationProperties imageProps) {
        this.imageStore = imageStore; this.imageProps = imageProps;
    }

    /**
     * An image with no displayable URL yet: when it belongs to the optimization pipeline, say precisely why — the
     * pipeline is not serving (SHADOW/OFF: use the regular upload) or the photo is still being optimized (poll
     * {@code GET /api/v1/media/images/{id}} until READY, then post). Otherwise the generic "not ready".
     */
    private BadRequestException notReadyImage(UUID id) {
        if (imageStore != null && imageProps != null) {
            try {
                var row = imageStore.find(id).orElse(null);
                if (row != null) {
                    if (!imageProps.active()) {
                        return new BadRequestException("Optimized images are not being served yet; upload this photo with the regular upload.",
                                "IMAGE_PIPELINE_NOT_ACTIVE");
                    }
                    if (row.status() == ak.dev.nibras.app.media.image.ImageModel.Status.REJECTED
                            || row.status() == ak.dev.nibras.app.media.image.ImageModel.Status.FAILED) {
                        return new BadRequestException("This photo could not be processed (" + row.status() + ").", "MEDIA_NOT_READY");
                    }
                    return new BadRequestException("This photo is still being optimized; try again in a moment (poll /api/v1/media/images/"
                            + id + " until READY).", "MEDIA_NOT_READY");
                }
            } catch (RuntimeException ignored) { /* fall through to the generic answer */ }
        }
        return new BadRequestException("Media " + id + " has no file yet; finish the upload first.", "MEDIA_NOT_READY");
    }

    /**
     * @throws BadRequestException when an id is unknown, belongs to someone else,
     *         failed processing, or is not an image, video or audio file
     */
    public Resolved resolve(UUID ownerId, List<String> rawIds) {
        List<UUID> ids = new ArrayList<>();
        for (String raw : rawIds) {
            if (raw == null || raw.isBlank()) continue;
            try {
                UUID id = UUID.fromString(raw.trim());
                if (!ids.contains(id)) ids.add(id);
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Not a media id: " + raw, "INVALID_MEDIA_ID");
            }
        }
        if (ids.size() > MAX_MEDIA) {
            throw new BadRequestException("A post can carry at most " + MAX_MEDIA + " files.", "TOO_MANY_MEDIA");
        }
        Map<UUID, MediaAsset> found = new HashMap<>();
        assets.findAllById(ids).forEach(a -> found.put(a.getId(), a));
        Map<UUID, MediaVariantHydrator.VariantSet> sets = variants.load(new HashSet<>(ids));

        List<String> urls = new ArrayList<>(), types = new ArrayList<>(), kept = new ArrayList<>();
        String thumbnail = null;
        for (UUID id : ids) {
            MediaAsset a = found.get(id);
            if (a == null || !ownerId.equals(a.getOwnerId())) {
                throw new BadRequestException("Media " + id + " does not exist or is not yours.", "MEDIA_NOT_FOUND");
            }
            if (a.getStatus() != MediaStatus.READY && a.getStatus() != MediaStatus.PROCESSING) {
                throw new BadRequestException("Media " + id + " is not ready (" + a.getStatus() + ").", "MEDIA_NOT_READY");
            }
            var set = sets.get(id);
            Map<String, String> v = set == null ? Map.of() : set.variants();
            String kind = kind(a.getType());
            String url = "VIDEO".equals(kind) && (set == null || !set.processing())
                    ? MediaVariants.bestVideoUrl(v)
                    : "IMAGE".equals(kind) ? MediaVariants.primaryUrl(v) : v.getOrDefault("original", MediaVariants.primaryUrl(v));
            if (url == null) {
                if ("IMAGE".equals(kind)) throw notReadyImage(id);
                throw new BadRequestException("Media " + id + " has no file yet; finish the upload first.", "MEDIA_NOT_READY");
            }
            if (thumbnail == null && "VIDEO".equals(kind)) thumbnail = MediaVariants.thumbnailUrl(v);
            urls.add(url);
            types.add(kind);
            kept.add(id.toString());
        }
        return new Resolved(urls, types, kept, thumbnail);
    }

    private static String kind(MediaAssetType type) {
        return switch (type) {
            case IMAGE -> "IMAGE";
            case VIDEO, FILM, VIDEO_CLIP -> "VIDEO";
            case AUDIO -> "AUDIO";
            default -> throw new BadRequestException("Only images, videos and audio can be attached to a post.",
                    "MEDIA_KIND_NOT_ALLOWED");
        };
    }
}
