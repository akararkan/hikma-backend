package ak.dev.nibras.app.media.video;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Builds the HLS master playlist (spec §6) from the renditions that exist right now. Pure — so "starts on the lowest ready
 * rung", "AV1 variants listed alongside H.264", "no variant without a playlist" are unit-tested.
 */
public final class HlsMaster {

    private HlsMaster() { }

    /** One HLS variant: the rung playlist's path relative to the master ({@code 480/h264/playlist.m3u8}). */
    public record Entry(int rung, String codec, int width, int height, double fps, long videoBitsPerSecond, long audioBitsPerSecond,
                        long averageBitsPerSecond, boolean hasAudio, String relativePlaylist) { }

    public static String build(List<Entry> entries) {
        StringBuilder sb = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n");
        // lowest ready rung first: players begin there before bandwidth estimation kicks in; per rung H.264 before AV1
        entries.stream()
                .sorted(Comparator.comparingInt(Entry::rung).thenComparing(e -> e.codec().equals("h264") ? 0 : 1))
                .forEach(e -> {
                    long peak = (long) ((e.videoBitsPerSecond() + e.audioBitsPerSecond()) * 1.15);
                    sb.append("#EXT-X-STREAM-INF:BANDWIDTH=").append(Math.max(peak, 1));
                    if (e.averageBitsPerSecond() > 0) sb.append(",AVERAGE-BANDWIDTH=").append(e.averageBitsPerSecond());
                    sb.append(",RESOLUTION=").append(e.width()).append('x').append(e.height());
                    if (e.fps() > 0) sb.append(",FRAME-RATE=").append(String.format(Locale.ROOT, "%.3f", e.fps()));
                    sb.append(",CODECS=\"").append(codecs(e)).append("\"\n").append(e.relativePlaylist()).append('\n');
                });
        return sb.toString();
    }

    // ── BF3: WebVTT subtitle renditions ─────────────────────────────────────────

    /** One caption track as an HLS subtitle rendition. {@code uri} is absolute (or resolvable from the master's URL). */
    public record SubtitleTrack(String language, String name, String uri) { }

    public static final String SUBTITLE_GROUP = "subs";

    /**
     * Adds {@code #EXT-X-MEDIA:TYPE=SUBTITLES} renditions to a stored master and references the group from every
     * {@code #EXT-X-STREAM-INF}. Variant URIs are passed through {@code resolveVariant} (the stored master uses paths
     * relative to its own key; a master served from another URL must make them absolute). Pure; an empty track list
     * returns the master with only the variant URIs resolved. Idempotent: an existing {@code SUBTITLES=} attribute or
     * subtitle media line is replaced, never duplicated.
     */
    public static String withSubtitles(String master, List<SubtitleTrack> tracks, java.util.function.UnaryOperator<String> resolveVariant) {
        String[] lines = master.replace("\r\n", "\n").split("\n");
        boolean subs = tracks != null && !tracks.isEmpty();
        StringBuilder out = new StringBuilder();
        boolean inserted = false;
        boolean expectUri = false;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty()) continue;
            if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=SUBTITLES")) continue;      // rebuilt below
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                if (subs && !inserted) { appendMedia(out, tracks); inserted = true; }
                String attrs = line.replaceAll(",SUBTITLES=\"[^\"]*\"", "");
                out.append(subs ? attrs + ",SUBTITLES=\"" + SUBTITLE_GROUP + "\"" : attrs).append('\n');
                expectUri = true;
                continue;
            }
            if (!line.startsWith("#")) {
                out.append(expectUri ? resolveVariant.apply(line) : line).append('\n');
                expectUri = false;
                continue;
            }
            out.append(line).append('\n');
        }
        if (subs && !inserted) appendMedia(out, tracks);
        return out.toString();
    }

    private static void appendMedia(StringBuilder out, List<SubtitleTrack> tracks) {
        for (SubtitleTrack t : tracks) {
            out.append("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"").append(SUBTITLE_GROUP).append("\",NAME=\"")
                    .append(quoted(t.name())).append("\",LANGUAGE=\"").append(quoted(t.language()))
                    .append("\",DEFAULT=NO,AUTOSELECT=YES,FORCED=NO,URI=\"").append(quoted(t.uri())).append("\"\n");
        }
    }

    /** A one-segment WebVTT media playlist for a whole caption file (VOD). */
    public static String subtitlePlaylist(String vttUri, Long durationMs) {
        double secs = durationMs == null || durationMs <= 0 ? 1.0 : durationMs / 1000.0;
        long target = (long) Math.ceil(secs);
        return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:" + Math.max(1, target) + "\n#EXT-X-MEDIA-SEQUENCE:0\n"
                + "#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:" + String.format(Locale.ROOT, "%.3f", secs) + ",\n" + vttUri + "\n#EXT-X-ENDLIST\n";
    }

    /** Quoted-string attribute values may not contain a double quote or a line break (RFC 8216 §4.2). */
    static String quoted(String s) {
        return s == null ? "" : s.replace("\"", "'").replace('\n', ' ').replace('\r', ' ');
    }

    static String codecs(Entry e) {
        String v = e.codec().equals("av1") ? "av01.0.08M.08"
                : (long) e.width() * e.height() * e.fps() > 1920.0 * 1080 * 30.5 ? "avc1.64002A" : (e.height() > 720 || e.width() > 1280 ? "avc1.640029" : "avc1.64001F");
        return e.hasAudio() ? v + ",mp4a.40.2" : v;
    }
}
