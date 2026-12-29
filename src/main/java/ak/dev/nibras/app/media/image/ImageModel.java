package ak.dev.nibras.app.media.image;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Value types of the image optimization pipeline. Pure data — no framework dependencies. */
public final class ImageModel {

    private ImageModel() { }

    /** The §9.2 state machine. */
    public enum Status {
        UPLOADED, VALIDATING, PROCESSING, PARTIAL, READY, REJECTED, FAILED;

        /** Allowed moves. REJECTED is terminal; FAILED / READY can be re-run (manual retry, new version). */
        public Set<Status> next() {
            return switch (this) {
                case UPLOADED -> Set.of(VALIDATING, PROCESSING, READY, PARTIAL, REJECTED, FAILED);
                case VALIDATING -> Set.of(PROCESSING, READY, PARTIAL, REJECTED, FAILED);
                case PROCESSING -> Set.of(READY, PARTIAL, REJECTED, FAILED, PROCESSING);
                case PARTIAL -> Set.of(READY, PROCESSING, FAILED, REJECTED, PARTIAL);
                case READY -> Set.of(PROCESSING, READY);
                case FAILED -> Set.of(PROCESSING, READY, PARTIAL);
                case REJECTED -> Set.of();
            };
        }

        public boolean canMoveTo(Status to) { return this == to || next().contains(to); }

        /** A client may show the image (some displayable variants exist). */
        public boolean displayable() { return this == READY || this == PARTIAL; }
    }

    public enum Lane { FAST, ENHANCE }

    /** Variant names as stored (upper case) and as sent to clients (lower case). */
    public enum Variant {
        THUMB, THUMB2X, SMALL, MEDIUM, LARGE, FULL, SHARE;

        public String clientName() { return name().toLowerCase(); }

        public static Variant parse(String s) {
            return valueOf(s.trim().toUpperCase().replace("@", ""));
        }
    }

    /** Output formats. {@code mime} is what the file is served as. */
    public enum Format {
        AVIF("avif", "image/avif", "avif"), WEBP("webp", "image/webp", "webp"),
        JPEG("jpeg", "image/jpeg", "jpg"), PNG("png", "image/png", "png");

        public final String wire;
        public final String mime;
        public final String ext;

        Format(String wire, String mime, String ext) { this.wire = wire; this.mime = mime; this.ext = ext; }

        public static Format parse(String s) {
            for (Format f : values()) if (f.wire.equalsIgnoreCase(s) || f.ext.equalsIgnoreCase(s)) return f;
            throw new IllegalArgumentException("unknown image format: " + s);
        }
    }

    /** One produced (or aliased) file as the worker reports it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record VariantResult(String variant, String format, String mime, int width, int height, long sizeBytes,
                                Integer quality, boolean lossless, Integer effort, String metric, BigDecimal score,
                                boolean noGain, AliasRef aliasOf, String storageKey, Integer encodeMs) { }

    /** "This variant is the same file as {@code variant}/{@code format}" — no bytes of its own. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AliasRef(String variant, String format) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Placeholder(String type, String value, String dominantColor) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Analysis(String format, String mime, Integer width, Integer height, Boolean hasRealAlpha,
                           Boolean animated, String contentClass, Placeholder placeholder, Long phash,
                           Integer orientation, String sha256, Long sizeBytes) { }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record JobError(String code, String message, boolean permanent) { }

    /**
     * What a worker publishes when a lane finishes. {@code status}: OK | PARTIAL | REJECTED | FAILED.
     * Applying the same message twice is a no-op (variants are upserted on a natural key).
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ResultMessage(UUID imageId, String lane, Integer processingVersion, String configHash,
                                String status, Analysis analysis, List<VariantResult> variants, JobError error,
                                Map<String, Object> timings, String workerId) { }

    /** The job the API publishes; the worker needs nothing else (config rides along). */
    /** {@code variantPrefix} (BF3): {@code images/} for public surfaces, {@code chat-private/images/} for chat photos. */
    public record JobMessage(UUID imageId, UUID ownerId, String lane, String originalKey, String originalSha256,
                             int processingVersion, String configHash, String surface, Integer tierCap,
                             String source, int attempt, Map<String, Object> config, String variantPrefix) {
        public JobMessage(UUID imageId, UUID ownerId, String lane, String originalKey, String originalSha256,
                          int processingVersion, String configHash, String surface, Integer tierCap,
                          String source, int attempt, Map<String, Object> config) {
            this(imageId, ownerId, lane, originalKey, originalSha256, processingVersion, configHash, surface, tierCap,
                    source, attempt, config, ImageKeys.variantPrefixFor(surface));
        }
    }
}
