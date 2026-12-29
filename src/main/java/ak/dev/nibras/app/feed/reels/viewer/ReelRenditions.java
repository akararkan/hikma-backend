package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.Rendition;
import ak.dev.nibras.app.media.video.RenditionRow;

import java.util.*;
import java.util.function.Function;

/**
 * The per-rung playback list behind Data saver (v2 extras §A). Pure, so the choice of {@code dataSaverUrl} is unit-tested.
 *
 * <p>Players that cannot cap their own bitrate (expo-video, Safari's native HLS) play {@code dataSaverUrl} directly:
 * the rendition closest to {@link #SAVER_RUNG} without going above it, or the lowest one when every rung is above it.
 * Only H.264 rungs are listed (AV1 is a promotion extra that not every device decodes).</p>
 */
public final class ReelRenditions {

    /** Data saver target: 480p short edge. */
    public static final int SAVER_RUNG = 480;

    private static final Map<String, Integer> LEGACY_KEYS = Map.of("v360", 360, "v480", 480, "v720", 720, "v1080", 1080);

    private ReelRenditions() { }

    public record Result(List<Rendition> renditions, String dataSaverUrl) {
        public static final Result EMPTY = new Result(List.of(), null);
    }

    /**
     * @param rows     new-pipeline renditions of the current processing version (may be empty)
     * @param legacy   legacy client variant map ({@code v360 … v1080} progressive MP4s), may be null
     * @param urlFor   storage key → playable URL
     */
    public static Result build(List<RenditionRow> rows, Map<String, String> legacy, Function<String, String> urlFor) {
        TreeMap<Integer, Rendition> byRung = new TreeMap<>();
        if (rows != null) {
            for (RenditionRow r : rows) {
                if (r == null || r.storageKey() == null || "av1".equalsIgnoreCase(r.codec())) continue;
                String url = urlFor.apply(r.storageKey());
                if (url == null) continue;
                Rendition prev = byRung.get(r.rung());
                boolean hls = "hls_cmaf".equalsIgnoreCase(r.packaging());
                Long bitrate = r.videoBitrate() == null ? null : r.videoBitrate() + (r.audioBitrate() == null ? 0 : r.audioBitrate());
                Rendition next = new Rendition(r.rung(), r.width(), r.height(),
                        bitrate != null ? bitrate : prev == null ? null : prev.bitrate(),
                        hls ? url : prev == null ? null : prev.hlsUrl(),
                        hls ? (prev == null ? null : prev.mp4Url()) : url);
                byRung.put(r.rung(), next);
            }
        }
        if (byRung.isEmpty() && legacy != null) {
            for (Map.Entry<String, Integer> e : LEGACY_KEYS.entrySet()) {
                String url = legacy.get(e.getKey());
                if (url != null && !url.isBlank()) byRung.put(e.getValue(), new Rendition(e.getValue(), null, null, null, null, url));
            }
        }
        if (byRung.isEmpty()) return Result.EMPTY;
        List<Rendition> list = new ArrayList<>(byRung.values());          // lowest first
        Map.Entry<Integer, Rendition> pick = byRung.floorEntry(SAVER_RUNG);
        if (pick == null) pick = byRung.firstEntry();
        Rendition p = pick.getValue();
        return new Result(list, p.hlsUrl() != null ? p.hlsUrl() : p.mp4Url());
    }
}
