package ak.dev.nibras.app.chat.voice;

/**
 * Loudness profile of a voice message (spec §3.3): about 64 values from 0 to 255 that the UI draws instantly.
 * Pure — it only needs decoded 16-bit mono samples.
 *
 * <p>Each value is the bucket's absolute PEAK scaled to 0..255 (linear, not normalised per message), so a quiet
 * recording stays visibly quiet and "no sound recorded" can be told from "speech" by the values alone.</p>
 */
public final class WaveformMath {

    private WaveformMath() {}

    /** @param pcmLe signed 16-bit little-endian mono samples */
    public static byte[] fromPcm16(byte[] pcmLe, int buckets) {
        int samples = pcmLe.length / 2;
        byte[] out = new byte[buckets];
        if (samples == 0) return out;
        for (int b = 0; b < buckets; b++) {
            int from = (int) ((long) b * samples / buckets);
            int to = (int) ((long) (b + 1) * samples / buckets);
            if (to <= from) to = Math.min(samples, from + 1);
            int peak = 0;
            for (int i = from; i < to; i++) {
                int v = (short) ((pcmLe[2 * i] & 0xFF) | (pcmLe[2 * i + 1] << 8));
                int a = Math.abs(v);
                if (a > peak) peak = a;
            }
            out[b] = (byte) Math.min(255, Math.round(peak * 255f / 32768f));
        }
        return out;
    }

    public static int max(byte[] waveform) {
        int m = 0;
        for (byte v : waveform) m = Math.max(m, v & 0xFF);
        return m;
    }

    /** "No sound detected" (§3.1): even the loudest bucket is below the threshold. */
    public static boolean isSilent(byte[] waveform, int peakThreshold) {
        return max(waveform) < peakThreshold;
    }

    public static long durationMs(int pcmBytes, int sampleRateHz) {
        return (long) (pcmBytes / 2) * 1000L / sampleRateHz;
    }
}
