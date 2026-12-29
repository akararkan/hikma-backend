package ak.dev.nibras.app.media.video;

import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.UUID;

/** Storage key layout (spec §11). Originals are private; every derived key is versioned and immutable. */
public final class VideoKeys {

    private VideoKeys() { }

    /** {@code originals/{yyyy}/{mm}/{videoId}/{sha256}.{ext}} — blocked in the media proxy, never CDN-served. */
    public static String original(UUID id, String sha256OrName, String ext, ZonedDateTime when) {
        return String.format(Locale.ROOT, "originals/%04d/%02d/%s/%s.%s", when.getYear(), when.getMonthValue(), id, sha256OrName, safeExt(ext));
    }

    public static String prefix(UUID id, int version) { return "videos/" + id + "/v" + version + "/"; }

    public static String mp4(UUID id, int version, int rung, String codec) {
        return prefix(id, version) + "mp4/" + rung + (codec.equals("av1") ? "_av1" : "") + ".mp4";
    }

    public static String hlsMaster(UUID id, int version) { return prefix(id, version) + "hls/master.m3u8"; }

    /** {@code videos/{id}/v{n}/hls/{rung}/{codec}/…} — a remuxed ("copy") rung is H.264 on the wire. */
    public static String hlsDir(UUID id, int version, int rung, String codec) {
        return prefix(id, version) + "hls/" + rung + "/" + (codec.equals("av1") ? "av1" : "h264") + "/";
    }

    public static String poster(UUID id, int version) { return prefix(id, version) + "poster.jpg"; }

    /** The legacy/new worker both refuse to serve these through the public proxy. */
    public static boolean isPrivate(String key) { return key != null && (key.startsWith("originals/") || key.startsWith("raw/")); }

    /** {@code videos/{id}/…} → id, else null: lets the proxy ask the exposure gate. */
    public static UUID videoIdOfKey(String key) {
        if (key == null || !key.startsWith("videos/")) return null;
        int end = key.indexOf('/', 7);
        if (end < 0) return null;
        try { return UUID.fromString(key.substring(7, end)); } catch (IllegalArgumentException e) { return null; }
    }

    static String safeExt(String ext) {
        String e = ext == null ? "" : ext.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return e.isEmpty() || e.length() > 5 ? "bin" : e;
    }
}
