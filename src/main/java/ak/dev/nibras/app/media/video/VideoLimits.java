package ak.dev.nibras.app.media.video;

import java.util.Locale;
import java.util.UUID;

/**
 * The 30 MiB rule as plain arithmetic (spec §3.1): {@code size <= max} is accepted, {@code size == max + 1} is not.
 * Pure and static so every enforcement layer — client mirror, presign, completion, multipart filter, ingest, chunked
 * sessions and the worker re-check — decides with the very same function and the boundary can be unit tested once.
 */
public final class VideoLimits {

    private VideoLimits() { }

    /** 30 MiB. */
    public static final long DEFAULT_MAX_BYTES = 31_457_280L;

    /** True when {@code sizeBytes} is within the limit (inclusive). A non-positive size is never acceptable. */
    public static boolean within(long sizeBytes, long maxBytes) {
        return sizeBytes > 0 && sizeBytes <= maxBytes;
    }

    public static boolean exceeds(long sizeBytes, long maxBytes) {
        return sizeBytes > maxBytes;
    }

    /** "30 MB" for the user-facing text: whole mebibytes print as an integer, otherwise one decimal. */
    public static String humanMb(long bytes) {
        double mib = bytes / 1_048_576.0;
        if (Math.abs(mib - Math.rint(mib)) < 1e-9) return ((long) Math.rint(mib)) + " MB";
        return String.format(Locale.ROOT, "%.1f MB", mib);
    }

    /** Kinds that the video limit applies to: anything classified as VIDEO by declared MIME or extension. */
    public static boolean looksLikeVideo(String contentType, String filename) {
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("video/")) return true;
        if (filename != null) {
            int dot = filename.lastIndexOf('.');
            if (dot >= 0 && dot < filename.length() - 1) {
                return switch (filename.substring(dot + 1).toLowerCase(Locale.ROOT)) {
                    case "mp4", "mov", "webm", "mkv", "avi", "m4v", "3gp" -> true;
                    default -> false;
                };
            }
        }
        return false;
    }

    /** Use-case name for a media surface key (reel / post / story / chat / research). */
    public static String useCaseOfSurface(String surfaceName, boolean reel) {
        if (reel) return "reel";
        if (surfaceName == null) return "post";
        String s = surfaceName.toUpperCase(Locale.ROOT);
        if (s.startsWith("STORY")) return "story";
        if (s.startsWith("CHAT")) return "chat";
        if (s.startsWith("RESEARCH") || s.startsWith("QNA")) return "research";
        return "post";
    }

    /** Sticky-by-owner helper kept here so the worker and the API agree on rollout membership. */
    public static int bucket(UUID ownerId) {
        return ownerId == null ? 0 : Math.floorMod(ownerId.hashCode(), 100);
    }
}
