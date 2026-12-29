package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.image.ImageStore;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import ak.dev.nibras.app.media.image.ImageStore.StoredVariant;
import ak.dev.nibras.app.research.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * BF3: the optimized versions of chat photos (Nibras_Image_Optimization_Prompt_Enhanced.md, applied to a private
 * surface).
 *
 * <p>A chat photo is enrolled in the image pipeline like any other image, but its derived files are written under
 * {@code chat-private/images/…} (see {@code ImageKeys.variantPrefixFor}), a prefix the public media proxy refuses.
 * The only way to reach them is the short-lived URL this class signs — and it is only ever called while building a
 * message page for a viewer the chat layer has already checked is a current member, exactly like the original file's
 * signed URL. Nothing here is mirrored into the public rendition table.</p>
 *
 * <ul>
 *   <li>Mode {@code OFF}: nothing is enrolled, nothing is returned.</li>
 *   <li>Mode {@code SHADOW}: the worker runs, results are recorded for operators, clients see nothing new.</li>
 *   <li>Mode {@code ACTIVE}: once the FAST lane made the photo displayable, refs carry {@code variants}
 *       ({@code optMediumWebp}, {@code optThumb2xAvif}, …), {@code thumbhash} and {@code dominantColor}.</li>
 * </ul>
 * Best-effort by construction: any failure returns no variants, so the client keeps using the original URL.
 */
@Slf4j
@Component
public class ChatImageVariants {

    /** What one photo gains. {@code width}/{@code height} are the oriented pixel size, for layout before load. */
    public record Optimized(Map<String, String> variants, String thumbhash, String dominantColor, Integer width, Integer height) { }

    private final ImageStore images;
    private final ImageOptimizationProperties imageProps;
    private final ChatMediaProperties chatProps;
    private final S3StorageService storage;

    public ChatImageVariants(ImageStore images, ImageOptimizationProperties imageProps, ChatMediaProperties chatProps,
                             S3StorageService storage) {
        this.images = images; this.imageProps = imageProps; this.chatProps = chatProps; this.storage = storage;
    }

    /** @param assetIds the media-asset ids of READY, non-view-once chat photos; the caller has checked membership. */
    public Map<UUID, Optimized> forAssets(Collection<UUID> assetIds) {
        Map<UUID, Optimized> out = new HashMap<>();
        if (assetIds == null || assetIds.isEmpty() || !imageProps.active()) return out;
        try {
            List<ImageRow> rows = images.findAll(assetIds);
            if (rows.isEmpty()) return out;
            Map<UUID, List<StoredVariant>> variants = images.currentVariants(rows.stream().map(ImageRow::id).toList());
            int minutes = Math.max(1, (chatProps.getAttachments().getUrlTtlSeconds() + 59) / 60);
            for (ImageRow r : rows) {
                if (!r.status().displayable()) continue;                    // FAST lane not done: keep the original
                Map<String, String> urls = signed(variants.getOrDefault(r.id(), List.of()), minutes);
                String thumbhash = "thumbhash".equalsIgnoreCase(r.placeholderType()) ? r.placeholderHash() : null;
                if (urls.isEmpty() && thumbhash == null && r.dominantColor() == null) continue;
                out.put(r.id(), new Optimized(urls, thumbhash, r.dominantColor(), r.width(), r.height()));
            }
        } catch (RuntimeException e) {
            log.debug("[CHAT-IMG] optimized variants skipped: {}", e.toString());
            return new HashMap<>();
        }
        return out;
    }

    /** {@code MEDIUM/webp} → {@code optMediumWebp}: the same client keys posts use (MediaVariants.optimizedKey). */
    private Map<String, String> signed(List<StoredVariant> vs, int minutes) {
        Map<String, String> out = new LinkedHashMap<>();
        for (StoredVariant v : vs) {
            if (v.storageKey() == null) continue;
            String clientKey = MediaVariants.optimizedKey("img_" + v.variant().toLowerCase(Locale.ROOT) + "_" + v.format().toLowerCase(Locale.ROOT));
            if (clientKey == null || out.containsKey(clientKey)) continue;
            out.put(clientKey, storage.getPreSignedUrl(v.storageKey(), minutes));
        }
        return out;
    }
}
