package ak.dev.nibras.app.moderation.safety;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Chooses the bounded set of video frames ShieldGemma 2 scores (spec §7). A pure function over timestamps — the
 * actual extraction is {@link FrameExtractor}. The first model stays the dense scanner; this picks:
 *
 * <ol>
 *   <li><b>boundary</b> frames — the first frame and the chosen poster frame (highest priority);</li>
 *   <li><b>peak</b> frames — the highest-scoring frame of each of the top suspicious first-model segments;</li>
 *   <li><b>coverage</b> frames — evenly spaced across the whole video so harm the first model cannot see is still sampled everywhere;</li>
 *   <li>optionally <b>scene-change</b> frames so brief cuts are not skipped.</li>
 * </ol>
 *
 * Over {@code max-frames}, lower-priority picks are dropped (coverage is thinned evenly, never truncated at one end).
 * {@link #maxGapMs} reports the longest unsampled stretch: any event shorter than it can be missed — this is the
 * "minimum detectable duration" the design note must state.
 */
public final class FrameSelector {

    public enum Reason { BOUNDARY_FIRST, POSTER, PEAK, COVERAGE, SCENE }

    public record Pick(long tMs, Reason reason) {}

    /** One first-model per-frame score. */
    public record Sample(long tMs, double score) {}

    private FrameSelector() { }

    public static List<Pick> select(long durationMs, List<Sample> firstModelSeries, Long posterMs, List<Long> sceneMs,
                                    ShieldGemmaProperties.Video cfg, double suspiciousFrom) {
        if (durationMs <= 0) return List.of(new Pick(0, Reason.BOUNDARY_FIRST));
        long minGap = Math.round(cfg.getMinGapSec() * 1000);
        long last = Math.max(0, durationMs - 1);

        List<Pick> must = new ArrayList<>();
        must.add(new Pick(0, Reason.BOUNDARY_FIRST));
        if (posterMs != null) must.add(new Pick(clamp(posterMs, 0, last), Reason.POSTER));

        List<Pick> peaks = new ArrayList<>();
        if (firstModelSeries != null && !firstModelSeries.isEmpty()) {
            List<Sample> sorted = new ArrayList<>(firstModelSeries);
            sorted.sort(Comparator.comparingLong(Sample::tMs));
            // segments of consecutive suspicious samples (gap > 2s starts a new segment)
            List<Sample> segPeaks = new ArrayList<>();
            Sample peak = null;
            long prev = Long.MIN_VALUE;
            for (Sample s : sorted) {
                if (s.score() < suspiciousFrom) continue;
                if (peak != null && s.tMs() - prev > 2000) { segPeaks.add(peak); peak = null; }
                if (peak == null || s.score() > peak.score()) peak = s;
                prev = s.tMs();
            }
            if (peak != null) segPeaks.add(peak);
            segPeaks.sort(Comparator.comparingDouble(Sample::score).reversed());
            for (Sample s : segPeaks.subList(0, Math.min(cfg.getPeakFrames(), segPeaks.size()))) {
                peaks.add(new Pick(clamp(s.tMs(), 0, last), Reason.PEAK));
            }
        }

        List<Pick> coverage = new ArrayList<>();
        long step = Math.max(1, Math.round(cfg.getCoverageIntervalSec() * 1000));
        for (long t = step / 2; t < durationMs; t += step) coverage.add(new Pick(t, Reason.COVERAGE));

        List<Pick> scenes = new ArrayList<>();
        if (cfg.isSceneChange() && sceneMs != null) {
            for (Long t : sceneMs) if (t != null) scenes.add(new Pick(clamp(t, 0, last), Reason.SCENE));
        }

        List<Pick> chosen = new ArrayList<>();
        addAll(chosen, must, minGap, cfg.getMaxFrames());
        addAll(chosen, peaks, minGap, cfg.getMaxFrames());
        int room = cfg.getMaxFrames() - chosen.size();
        // coverage is thinned evenly to fit what is left after boundary / peak picks (scenes get a slice too)
        int sceneRoom = scenes.isEmpty() ? 0 : Math.min(scenes.size(), Math.max(0, room / 4));
        addAll(chosen, thin(coverage, Math.max(0, room - sceneRoom)), minGap, cfg.getMaxFrames());
        addAll(chosen, thin(scenes, sceneRoom), minGap, cfg.getMaxFrames());

        chosen.sort(Comparator.comparingLong(Pick::tMs));
        return List.copyOf(chosen);
    }

    /** Longest stretch with no scored frame (start and end of the video count) — the shortest event guaranteed to be seen is this long. */
    public static long maxGapMs(List<Pick> picks, long durationMs) {
        if (picks.isEmpty()) return durationMs;
        long gap = picks.get(0).tMs();
        for (int i = 1; i < picks.size(); i++) gap = Math.max(gap, picks.get(i).tMs() - picks.get(i - 1).tMs());
        return Math.max(gap, durationMs - picks.get(picks.size() - 1).tMs());
    }

    private static void addAll(List<Pick> into, List<Pick> from, long minGap, int cap) {
        for (Pick p : from) {
            if (into.size() >= cap) return;
            boolean near = false;
            for (Pick q : into) if (Math.abs(q.tMs() - p.tMs()) < minGap) { near = true; break; }
            if (!near) into.add(p);
        }
    }

    /** Evenly spaced subset of exactly min(n, size) items. */
    static List<Pick> thin(List<Pick> in, int n) {
        if (n <= 0) return List.of();
        if (in.size() <= n) return in;
        List<Pick> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(in.get((int) Math.round((i + 0.5) * in.size() / n - 0.5)));
        return out;
    }

    private static long clamp(long v, long lo, long hi) { return Math.max(lo, Math.min(hi, v)); }
}
