package ak.dev.nibras.app.post.dto;

import java.util.Map;
import java.util.UUID;

/**
 * Rich per-item media descriptor on a post — the size-appropriate variant map
 * clients should render from ({@code thumb} in lists, {@code feed} in the
 * feed, {@code full} on zoom, {@code v720}/{@code v1080} for video). The
 * legacy flat {@code mediaUrls}/{@code mediaTypes} lists stay untouched for
 * older clients.
 *
 * @param url        best display URL for this item (video upgrades to the
 *                   ladder once processed)
 * @param variants   client variant map; empty for legacy (pre-pipeline) media
 * @param processing true while a video's rendition ladder is still being made
 * @param blurhash   compact placeholder hash (paint-before-bytes), null for
 *                   legacy media — additive, mapper-safe
 * @param thumbhash  ThumbHash placeholder from the optimized-image pipeline (expo-image
 *                   {@code placeholder.thumbhash}); null unless that pipeline is ACTIVE for the image
 * @param dominantColor {@code #rrggbb} average colour of the optimized image, null otherwise
 * @param aspectRatio width / height of the file (rotation already applied); null when the size is unknown. Create flow, additive.
 * @param fitMode    {@code FIT}, {@code FILL}, {@code EXPAND} or {@code PAN} — the author's choice; null on older posts
 * @param focal      where a {@code FILL} crop stays centered; null on older posts
 * @param altText    the author's description of this item; null when none
 * @param durationMs video length in milliseconds (same value as {@code durationSeconds}, finer); null for photos
 * @param posterUrl  poster frame of a video (same as {@code thumbnailUrl}); null for photos
 * @param status     may this item be opened full screen? {@code approved} (moderation cleared, has an address),
 *                   {@code pending} (its asset or its post is still in review) or {@code rejected} (its post was
 *                   removed). Media viewer brief, 2026-12-26, additive: clients open only {@code approved} items and
 *                   treat a missing value as not approved.
 */
public record PostMediaDto(
        String url,
        String type,
        String thumbnailUrl,
        UUID assetId,
        Map<String, String> variants,
        Boolean processing,
        Integer width,
        Integer height,
        Integer durationSeconds,
        String blurhash,
        String thumbhash,
        String dominantColor,
        Double aspectRatio,
        String fitMode,
        FocalPoint focal,
        String altText,
        Long durationMs,
        String posterUrl,
        String status) {

    public static final String APPROVED = "approved";
    public static final String PENDING = "pending";
    public static final String REJECTED = "rejected";

    /** The shape before {@code status} existed; the item carries no status (clients treat it as not approved). */
    public PostMediaDto(String url, String type, String thumbnailUrl, UUID assetId, Map<String, String> variants,
                        Boolean processing, Integer width, Integer height, Integer durationSeconds, String blurhash,
                        String thumbhash, String dominantColor, Double aspectRatio, String fitMode, FocalPoint focal,
                        String altText, Long durationMs, String posterUrl) {
        this(url, type, thumbnailUrl, assetId, variants, processing, width, height, durationSeconds, blurhash,
                thumbhash, dominantColor, aspectRatio, fitMode, focal, altText, durationMs, posterUrl, null);
    }

    /**
     * An item's status from its post's status and its own asset. A removed post's media is {@code rejected}; a post
     * or asset still in review is {@code pending}; an item with no address is never {@code approved}.
     */
    public static String statusOf(String postStatus, boolean assetHidden, String url) {
        if (postStatus != null && !"PUBLISHED".equalsIgnoreCase(postStatus)) {
            String s = postStatus.toUpperCase(java.util.Locale.ROOT);
            return s.contains("REMOVED") || s.contains("REJECT") || s.equals("DELETED") ? REJECTED : PENDING;
        }
        if (assetHidden || url == null || url.isBlank()) return PENDING;
        return APPROVED;
    }
}
