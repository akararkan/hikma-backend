package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import ak.dev.nibras.app.media.image.ImageStore.StoredVariant;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Builds {@code GET /api/v1/media/images/{id}} (spec §13.1). Variants carry every kept format as an explicit
 * {@code sources} list, ordered best-first (AVIF, WebP, JPEG/PNG), so a client can write a {@code <picture>} /
 * {@code srcset} — or a React Native source picker — with no guessing and no {@code Accept}-header negotiation.
 * Width and height of every variant are always present so layout never shifts while the image loads.
 *
 * <p>Access: the owner or staff. Everyone else reaches optimized files only through the post / profile that
 * embeds them, which is already gated by that entity's own visibility and moderation state (§9.2, #16).</p>
 */
@Service
public class ImageViewService {

    private static final List<String> FORMAT_ORDER = List.of("avif", "webp", "jpeg", "png");

    private final ImageStore store;
    private final S3StorageService storage;
    private final MediaCdnRewriter cdn;
    private final ImageOptimizationProperties props;

    public ImageViewService(ImageStore store, S3StorageService storage, MediaCdnRewriter cdn, ImageOptimizationProperties props) {
        this.store = store; this.storage = storage; this.cdn = cdn; this.props = props;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Source(String type, String url, long bytes, boolean alias) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record VariantView(int width, int height, List<Source> sources) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PlaceholderView(String type, String value, String dominantColor) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ImageView(UUID id, String status, Integer width, Integer height, boolean animated, Boolean hasAlpha,
                            String contentClass, PlaceholderView placeholder, Map<String, VariantView> variants,
                            int processingVersion, String errorCode, String errorMessage) { }

    public ImageView view(UUID imageId, UUID callerId, boolean staff) {
        ImageRow row = store.find(imageId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", imageId));
        if (!staff && !row.ownerId().equals(callerId)) {
            // Deliberately the same answer as a missing image — never confirm that someone else's id exists.
            throw new ResourceNotFoundException("Media", "id", imageId);
        }
        // SHADOW results are for operators: the owner sees status only, never files that are not being served yet.
        boolean exposeFiles = staff || props.active();
        Map<String, VariantView> out = new LinkedHashMap<>();
        if (exposeFiles && row.status().displayable()) {
            Map<String, List<Source>> byVariant = new LinkedHashMap<>();
            Map<String, int[]> dims = new LinkedHashMap<>();
            List<StoredVariant> all = new ArrayList<>(store.variants(row.id(), row.processingVersion()));
            all.sort(Comparator.comparingInt((StoredVariant v) -> variantRank(v.variant())).thenComparingInt(v -> FORMAT_ORDER.indexOf(v.format())));
            for (StoredVariant v : all) {
                String name = v.variant().toLowerCase(Locale.ROOT);
                byVariant.computeIfAbsent(name, k -> new ArrayList<>())
                        .add(new Source(v.mime(), urlOf(v.storageKey()), v.sizeBytes(), v.aliasOfId() != null));
                dims.putIfAbsent(name, new int[]{v.width(), v.height()});
            }
            byVariant.forEach((name, sources) -> out.put(name, new VariantView(dims.get(name)[0], dims.get(name)[1], sources)));
        }
        PlaceholderView ph = row.placeholderHash() == null && row.dominantColor() == null ? null
                : new PlaceholderView(row.placeholderType(), row.placeholderHash(), row.dominantColor());
        return new ImageView(row.id(), row.status().name(), row.width(), row.height(), row.animated(), row.hasRealAlpha(),
                row.contentClass(), ph, out, row.processingVersion(), row.errorCode(), row.errorMessage());
    }

    /** Public variants go through the CDN; a private chat photo's variants only ever as a short-lived signed URL. */
    private String urlOf(String key) {
        if (ImageKeys.isPrivate(key)) return storage.getPreSignedUrl(key, Math.max(1, props.getPresignMinutes()));
        return cdn.rewrite(storage.getPublicUrl(key));
    }

    private static int variantRank(String v) {
        return switch (v) { case "THUMB" -> 0; case "THUMB2X" -> 1; case "SMALL" -> 2; case "MEDIUM" -> 3; case "LARGE" -> 4; case "FULL" -> 5; default -> 6; };
    }

    /** Owner-or-staff check for the original: it is never public, only a short-lived signed URL (rule 1, #17). */
    public String originalUrl(UUID imageId, UUID callerId, boolean staff, int minutes) {
        ImageRow row = store.find(imageId).orElseThrow(() -> new ResourceNotFoundException("Media", "id", imageId));
        if (!staff && !row.ownerId().equals(callerId)) throw new ForbiddenException("Not your image.", "NOT_MEDIA_OWNER");
        return storage.getPreSignedUrl(row.originalKey(), minutes);
    }
}
