package ak.dev.nibras.app.chat.voice;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WaveformMathTest {

    private static byte[] pcm(int samples, java.util.function.IntUnaryOperator f) {
        byte[] b = new byte[samples * 2];
        for (int i = 0; i < samples; i++) { int v = f.applyAsInt(i); b[2 * i] = (byte) v; b[2 * i + 1] = (byte) (v >> 8); }
        return b;
    }

    @Test void silenceGivesAllZerosAndIsDetectedAsSilent() {
        byte[] w = WaveformMath.fromPcm16(pcm(8000, i -> 0), 64);
        assertThat(w).hasSize(64);
        assertThat(WaveformMath.max(w)).isZero();
        assertThat(WaveformMath.isSilent(w, 6)).isTrue();
    }

    @Test void aFullScaleBurstShowsUpInTheRightBucketOnly() {
        byte[] w = WaveformMath.fromPcm16(pcm(6400, i -> i >= 3200 && i < 3300 ? 32767 : 0), 64);
        int loud = -1;
        for (int i = 0; i < 64; i++) if ((w[i] & 0xFF) > 200) loud = i;
        assertThat(loud).isEqualTo(32);                                   // sample 3200 / 100 samples-per-bucket
        assertThat(w[10] & 0xFF).isZero();
        assertThat(WaveformMath.isSilent(w, 6)).isFalse();
    }

    @Test void valuesStayInZeroTo255AndFollowAbsolutePeak() {
        byte[] w = WaveformMath.fromPcm16(pcm(640, i -> -32768), 64);       // most negative sample: |v| = 32768
        for (byte v : w) assertThat(v & 0xFF).isEqualTo(255);
        byte[] half = WaveformMath.fromPcm16(pcm(640, i -> 16384), 64);
        for (byte v : half) assertThat(v & 0xFF).isBetween(127, 128);
    }

    @Test void shortInputStillProducesTheRequestedNumberOfBuckets() {
        assertThat(WaveformMath.fromPcm16(pcm(10, i -> 1000), 64)).hasSize(64);
        assertThat(WaveformMath.fromPcm16(new byte[0], 64)).hasSize(64);
    }

    @Test void durationComesFromTheSampleCount() {
        assertThat(WaveformMath.durationMs(16_000 * 3, 8000)).isEqualTo(3000);
        assertThat(WaveformMath.durationMs(0, 8000)).isZero();
    }
}
