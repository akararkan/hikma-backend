package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Format;
import ak.dev.nibras.app.media.image.ImageModel.Variant;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Object-storage key layout (spec §8):
 *
 * <pre>
 * originals/{yyyy}/{mm}/{imageId}/{sha256}.{ext}      PRIVATE — never served, never on the CDN
 * images/{imageId}/v{processingVersion}/{variant}.{ext}   public, immutable, versioned
 * images/{imageId}/v{processingVersion}/thumb@2x.webp
 * </pre>
 *
 * Keys are stored, URLs are derived — a CDN change is configuration, not a data migration. A
 * new {@code processingVersion} writes to a new path: an existing key is never overwritten.
 */
public final class ImageKeys {

    /** The proxy refuses to serve this prefix (see MediaController); only signed URLs reach it. */
    public static final String ORIGINALS_PREFIX = "originals/";
    public static final String IMAGES_PREFIX = "images/";
    /**
     * BF3: derived files of PRIVATE chat photos. The media proxy refuses {@code chat-private/} (MediaController), so
     * these are reachable only through short-lived URLs the chat layer signs for a current member of the conversation.
     */
    public static final String PRIVATE_CHAT_IMAGES_PREFIX = "chat-private/images/";

    /** Where an image's variants go, by the surface it was uploaded for. Chat media is never public. */
    public static String variantPrefixFor(String surface) {
        return "CHAT_MEDIA".equalsIgnoreCase(surface) ? PRIVATE_CHAT_IMAGES_PREFIX : IMAGES_PREFIX;
    }

    /** Keys that must never be turned into a public proxy/CDN URL. */
    public static boolean isPrivate(String key) {
        return key != null && (key.startsWith(PRIVATE_CHAT_IMAGES_PREFIX) || key.startsWith("chat-private/") || key.startsWith(ORIGINALS_PREFIX));
    }

    /** The directory a worker writes this image's version to (documentation and tests; results are checked by prefix). */
    public static String expectedVariantDir(String surface, UUID imageId, int processingVersion) {
        return "%s%s/v%d/".formatted(variantPrefixFor(surface), imageId, processingVersion);
    }

    private static final Set<String> SAFE_EXT = Set.of("jpg", "jpeg", "png", "gif", "webp", "avif", "heic", "heif", "bmp", "tif", "tiff");

    private ImageKeys() { }

    /** {@code shaOrSource}: the SHA-256 when the API saw the bytes, else the literal {@code source}. */
    public static String originalKey(UUID imageId, String shaOrSource, String extension, ZonedDateTime at) {
        ZonedDateTime t = at.withZoneSameInstant(ZoneOffset.UTC);
        String name = shaOrSource == null || shaOrSource.isBlank() ? "source" : shaOrSource.toLowerCase(Locale.ROOT);
        return "%s%04d/%02d/%s/%s.%s".formatted(ORIGINALS_PREFIX, t.getYear(), t.getMonthValue(), imageId, name, safeExt(extension));
    }

    public static String variantKey(UUID imageId, int processingVersion, Variant variant, Format format) {
        return variantKey(IMAGES_PREFIX, imageId, processingVersion, variant, format);
    }

    public static String variantKey(String prefix, UUID imageId, int processingVersion, Variant variant, Format format) {
        String name = variant == Variant.THUMB2X ? "thumb@2x" : variant.clientName();
        return "%s%s/v%d/%s.%s".formatted(prefix, imageId, processingVersion, name, format.ext);
    }

    public static boolean isOriginal(String key) { return key != null && key.startsWith(ORIGINALS_PREFIX); }

    /** Lower-cased, alphanumeric, ≤5 chars; anything else becomes {@code bin} (never a path-injection vector). */
    static String safeExt(String ext) {
        if (ext == null) return "bin";
        String e = ext.toLowerCase(Locale.ROOT).replaceAll("^\\.", "");
        return SAFE_EXT.contains(e) ? e : "bin";
    }
}
