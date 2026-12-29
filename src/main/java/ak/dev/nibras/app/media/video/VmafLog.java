package ak.dev.nibras.app.media.video;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Arrays;

/**
 * Parses libvmaf's JSON log ({@code log_fmt=json}) into the two numbers the gate uses (spec §5.1): the mean VMAF and the
 * worst-1 % guard. "Worst 1 %" is the 1st-percentile frame score (the value below which 1 % of the scored frames fall;
 * with fewer than 100 frames that is the minimum), so one ugly scene cannot hide behind a great average.
 */
public final class VmafLog {

    private VmafLog() { }

    public record Score(double mean, double p1, double min, int frames) { }

    public static Score parse(JsonNode root) {
        JsonNode frames = root.path("frames");
        if (frames.isArray() && frames.size() > 0) {
            double[] v = new double[frames.size()];
            int n = 0;
            for (JsonNode f : frames) {
                JsonNode vm = f.path("metrics").path("vmaf");
                if (vm.isNumber()) v[n++] = vm.asDouble();
            }
            if (n > 0) return of(Arrays.copyOf(v, n));
        }
        JsonNode pooled = root.path("pooled_metrics").path("vmaf");
        if (pooled.has("mean")) {
            double mean = pooled.path("mean").asDouble(), min = pooled.path("min").asDouble(mean);
            return new Score(mean, min, min, 0);
        }
        throw new IllegalArgumentException("libvmaf log has no vmaf scores");
    }

    public static Score of(double[] scores) {
        double[] s = scores.clone();
        Arrays.sort(s);
        double sum = 0;
        for (double d : s) sum += d;
        int idx = (int) Math.floor(0.01 * (s.length - 1));
        return new Score(sum / s.length, s[idx], s[0], s.length);
    }

    /** Pools several logs (the sample chunks of one search iteration) into one score over all their frames. */
    public static Score pool(java.util.List<double[]> perChunk) {
        int total = 0;
        for (double[] a : perChunk) total += a.length;
        double[] all = new double[total];
        int i = 0;
        for (double[] a : perChunk) { System.arraycopy(a, 0, all, i, a.length); i += a.length; }
        return of(all);
    }

    public static double[] frameScores(JsonNode root) {
        JsonNode frames = root.path("frames");
        double[] v = new double[frames.size()];
        int n = 0;
        for (JsonNode f : frames) {
            JsonNode vm = f.path("metrics").path("vmaf");
            if (vm.isNumber()) v[n++] = vm.asDouble();
        }
        return Arrays.copyOf(v, n);
    }
}
