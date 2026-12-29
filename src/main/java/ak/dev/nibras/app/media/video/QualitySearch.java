package ak.dev.nibras.app.media.video;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The CRF search of spec §5.3: find the <b>highest</b> CRF (smallest file) whose measured quality still meets the gate,
 * in at most {@code maxIterations} evaluations. Pure — the encode+measure step is injected — so the search is tested
 * without ffmpeg (bounds, iteration cap, "never below the floor").
 *
 * <p>A candidate passes when the mean score ≥ target <i>and</i> the worst-1 % score ≥ the guard. Between two bracketing
 * points the next CRF is linearly interpolated on the mean; with only one side known it jumps by the measured margin.
 * The last iteration is reserved for the floor (lowest allowed CRF) when nothing has passed yet, so a source that can
 * pass at all is never declared a failure merely because the search wandered.</p>
 */
public final class QualitySearch {

    private QualitySearch() { }

    public record Measure(double mean, double p1, long bytes) { }

    public record Point(int crf, Measure measure, boolean pass) { }

    /** @param bestCrf highest passing CRF, or {@code null} when none passed (even at the floor) */
    public record Result(Integer bestCrf, Measure best, List<Point> trail, int iterations, boolean floorFailed) {
        public boolean passed() { return bestCrf != null; }
    }

    /** Expected VMAF change per CRF step in the high-quality region — only used to size the first jump. */
    static final double SLOPE = 1.0;

    public static Result search(int start, int min, int max, int maxIterations, double target, double worst1,
                                IntFunction<Measure> eval) {
        int s = Math.max(min, Math.min(max, start));
        Map<Integer, Point> seen = new HashMap<>();
        List<Point> trail = new ArrayList<>();
        Integer lo = null, hi = null;          // lo: highest passing CRF; hi: lowest failing CRF above it
        int iterations = 0;
        int cur = s;
        while (iterations < maxIterations) {
            Point pt = seen.get(cur);
            if (pt == null) {
                Measure m = eval.apply(cur);
                pt = new Point(cur, m, m.mean() >= target && m.p1() >= worst1);
                seen.put(cur, pt);
                trail.add(pt);
                iterations++;
            }
            if (pt.pass()) { if (lo == null || cur > lo) lo = cur; }
            else { if (hi == null || cur < hi) hi = cur; }
            // a failing point below a passing one means the curve is non-monotonic (noise): trust the passing, keep bracket sane
            if (lo != null && hi != null && hi <= lo) hi = null;

            Integer next = nextCandidate(seen, lo, hi, min, max, target, worst1);
            if (next == null) break;
            // reserve the final evaluation for the floor when nothing has passed so far
            if (lo == null && iterations == maxIterations - 1 && !seen.containsKey(min)) next = min;
            cur = next;
        }
        if (lo == null) {
            boolean floorTried = seen.containsKey(min);
            return new Result(null, null, trail, iterations, floorTried || iterations >= maxIterations);
        }
        return new Result(lo, seen.get(lo).measure(), trail, iterations, false);
    }

    private static Integer nextCandidate(Map<Integer, Point> seen, Integer lo, Integer hi, int min, int max, double target, double worst1) {
        if (lo != null && hi != null) {
            if (hi - lo <= 1) return null;                                    // bracketed: lo is the answer
            Measure a = seen.get(lo).measure(), b = seen.get(hi).measure();
            double span = a.mean() - b.mean();
            int guess = (int) Math.round(lo + (span > 1e-6 ? (a.mean() - target) / span * (hi - lo) : (hi - lo) / 2.0));
            return Math.max(lo + 1, Math.min(hi - 1, guess));
        }
        if (lo != null) {                                                     // everything so far passes: try a higher CRF
            if (lo >= max) return null;
            Measure a = seen.get(lo).measure();
            int jump = Math.max(1, (int) Math.floor((a.mean() - target) / SLOPE));
            return Math.min(max, lo + jump);
        }
        if (hi != null) {                                                     // everything so far fails: go down
            if (hi <= min) return null;
            Measure b = seen.get(hi).measure();
            int jump = Math.max(1, (int) Math.ceil(Math.max(target - b.mean(), 0.5) / SLOPE));
            return Math.max(min, hi - jump);
        }
        return null;
    }
}
