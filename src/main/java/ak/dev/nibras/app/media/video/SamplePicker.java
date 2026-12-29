package ak.dev.nibras.app.media.video;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Chooses the sample chunks for the CRF search (spec §5.3): the highest-motion window, the darkest window, and evenly
 * spread filler — non-overlapping, in time order. Videos no longer than two chunks are sampled whole. Pure; the scan
 * numbers come from {@link FfmpegArgs#scan}.
 */
public final class SamplePicker {

    private SamplePicker() { }

    public record Sample(double start, double length) { }

    /** @param times  scan timestamps (seconds) @param ydif temporal difference (motion) @param yavg mean luma */
    public static List<Sample> pick(double duration, int chunks, double chunkLen, double[] times, double[] ydif, double[] yavg) {
        if (duration <= chunkLen * 2.0 || chunks <= 1) return List.of(new Sample(0, duration));
        double len = Math.min(chunkLen, duration / chunks);
        List<Sample> chosen = new ArrayList<>();
        int n = Math.min(times.length, Math.min(ydif.length, yavg.length));
        if (n > 4) {
            chosen.add(window(duration, len, times, ydif, n, true, chosen));
            Sample dark = window(duration, len, times, yavg, n, false, chosen);
            if (dark != null) chosen.add(dark);
        }
        chosen.removeIf(java.util.Objects::isNull);
        // evenly spread filler for the remaining slots
        int slots = chunks - chosen.size();
        for (int i = 0; i < slots; i++) {
            double centre = duration * (i + 1) / (slots + 1);
            double start = Math.max(0, Math.min(duration - len, centre - len / 2));
            Sample s = new Sample(start, len);
            if (!overlaps(s, chosen)) chosen.add(s);
        }
        chosen.sort(Comparator.comparingDouble(Sample::start));
        return chosen.isEmpty() ? List.of(new Sample(0, Math.min(duration, len))) : chosen;
    }

    /** Best window of {@code len} seconds by mean of {@code metric}: highest if {@code max}, else lowest; avoids already chosen. */
    private static Sample window(double duration, double len, double[] t, double[] metric, int n, boolean max, List<Sample> avoid) {
        Sample best = null;
        double bestVal = max ? -1e18 : 1e18;
        double step = Math.max(0.5, len / 4);
        for (double start = 0; start + len <= duration + 1e-6; start += step) {
            double sum = 0; int cnt = 0;
            for (int i = 0; i < n; i++) if (t[i] >= start && t[i] < start + len) { sum += metric[i]; cnt++; }
            if (cnt == 0) continue;
            double v = sum / cnt;
            Sample cand = new Sample(Math.min(start, Math.max(0, duration - len)), len);
            if (overlaps(cand, avoid)) continue;
            if (max ? v > bestVal : v < bestVal) { bestVal = v; best = cand; }
        }
        return best;
    }

    private static boolean overlaps(Sample s, List<Sample> others) {
        for (Sample o : others) {
            if (o != null && s.start() < o.start() + o.length() && o.start() < s.start() + s.length()) return true;
        }
        return false;
    }

    /** Parses {@code metadata=print} output: "frame:N pts:P pts_time:T" lines each followed by "lavfi.signalstats.*=V". */
    public static double[][] parseScan(String output) {
        List<double[]> rows = new ArrayList<>();
        double t = -1, ydif = 0, yavg = 0;
        boolean have = false;
        for (String line : output.split("\\R")) {
            int pt = line.indexOf("pts_time:");
            if (pt >= 0) {
                if (have) rows.add(new double[]{t, ydif, yavg});
                try { t = Double.parseDouble(line.substring(pt + 9).trim().split("\\s+")[0]); have = true; ydif = 0; yavg = 0; }
                catch (NumberFormatException e) { have = false; }
            } else if (line.startsWith("lavfi.signalstats.YDIF=")) {
                ydif = parse(line);
            } else if (line.startsWith("lavfi.signalstats.YAVG=")) {
                yavg = parse(line);
            }
        }
        if (have) rows.add(new double[]{t, ydif, yavg});
        double[] ts = new double[rows.size()], yd = new double[rows.size()], ya = new double[rows.size()];
        for (int i = 0; i < rows.size(); i++) { ts[i] = rows.get(i)[0]; yd[i] = rows.get(i)[1]; ya[i] = rows.get(i)[2]; }
        return new double[][]{ts, yd, ya};
    }

    private static double parse(String line) {
        try { return Double.parseDouble(line.substring(line.indexOf('=') + 1).trim()); } catch (NumberFormatException e) { return 0; }
    }
}
