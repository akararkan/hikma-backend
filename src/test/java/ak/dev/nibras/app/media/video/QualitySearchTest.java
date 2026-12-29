package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.QualitySearch.Measure;
import ak.dev.nibras.app.media.video.QualitySearch.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The CRF search of spec §5.3: bounds, iteration cap, "the highest CRF that still passes", the floor. */
class QualitySearchTest {

    /** A made-up but monotone model: VMAF falls by `slope` per CRF step from `at20`. */
    private static java.util.function.IntFunction<Measure> model(double at20, double slope, double p1Gap, List<Integer> calls) {
        return crf -> {
            calls.add(crf);
            double mean = at20 - slope * (crf - 20);
            return new Measure(mean, mean - p1Gap, (long) (1_000_000 / Math.pow(1.12, crf - 16)));
        };
    }

    @Test @DisplayName("finds the highest passing CRF and stays within the iteration cap")
    void findsHighestPassing() {
        List<Integer> calls = new ArrayList<>();
        Result r = QualitySearch.search(20, 16, 23, 5, 95.0, 85.0, model(97.5, 1.3, 4, calls));
        // mean ≥ 95 holds while 97.5 − 1.3·(crf−20) ≥ 95 → crf ≤ 21.9 → 21
        assertThat(r.passed()).isTrue();
        assertThat(r.bestCrf()).isEqualTo(21);
        assertThat(calls.size()).isLessThanOrEqualTo(5);
        assertThat(r.iterations()).isEqualTo(calls.size());
        assertThat(r.best().mean()).isGreaterThanOrEqualTo(95.0);
    }

    @Test @DisplayName("a source that passes everywhere ends at the CRF ceiling, not above it")
    void respectsMaxCrf() {
        List<Integer> calls = new ArrayList<>();
        Result r = QualitySearch.search(20, 16, 23, 5, 90.0, 70.0, model(99, 0.5, 2, calls));
        assertThat(r.bestCrf()).isEqualTo(23);
        assertThat(calls).allMatch(c -> c >= 16 && c <= 23);
    }

    @Test @DisplayName("#12 nothing passes even at the floor → no CRF is returned (the caller must fall back, never ship)")
    void floorFailure() {
        List<Integer> calls = new ArrayList<>();
        Result r = QualitySearch.search(20, 16, 23, 5, 95.0, 85.0, model(90, 1.0, 3, calls));
        assertThat(r.passed()).isFalse();
        assertThat(r.bestCrf()).isNull();
        assertThat(r.floorFailed()).isTrue();
        assertThat(calls).contains(16);                       // the floor WAS tried
        assertThat(calls).allMatch(c -> c >= 16);              // and nothing below it
        assertThat(calls.size()).isLessThanOrEqualTo(5);
    }

    @Test @DisplayName("the worst-1% guard can veto a good mean")
    void worstFramesGuard() {
        List<Integer> calls = new ArrayList<>();
        // mean is fine (97) but the worst frames sit 20 below it (77 < 85) at every CRF down to 16 → 97+1.2*4=101.8 … p1 = mean-20
        Result r = QualitySearch.search(20, 16, 23, 5, 95.0, 85.0, model(97, 1.2, 20, calls));
        assertThat(r.passed()).isFalse();
    }

    @Test @DisplayName("a noisy (non-monotone) measurement never produces a CRF that was not measured passing")
    void onlyMeasuredPassesAreReturned() {
        java.util.function.IntFunction<Measure> noisy = crf -> {
            double mean = switch (crf) { case 20 -> 96.0; case 21 -> 94.0; case 22 -> 96.2; default -> 93.0; };
            return new Measure(mean, mean - 3, 1000);
        };
        Result r = QualitySearch.search(20, 16, 23, 5, 95.0, 85.0, noisy);
        if (r.passed()) {
            Measure m = noisy.apply(r.bestCrf());
            assertThat(m.mean()).isGreaterThanOrEqualTo(95.0);
        }
        assertThat(r.trail().stream().filter(QualitySearch.Point::pass).map(QualitySearch.Point::crf)).contains(20);
    }

    @Test @DisplayName("the last iteration is reserved for the floor when nothing has passed yet")
    void reservesFloor() {
        List<Integer> calls = new ArrayList<>();
        // passes only at the floor: from 23 the search walks down; a tight cap must still land on 16
        java.util.function.IntFunction<Measure> m = crf -> { calls.add(crf); return new Measure(crf <= 16 ? 96 : 94, 90, 1); };
        Result r = QualitySearch.search(23, 16, 23, 3, 95.0, 85.0, m);
        assertThat(r.passed()).isTrue();
        assertThat(r.bestCrf()).isEqualTo(16);
        assertThat(calls.size()).isLessThanOrEqualTo(3);
    }

    @Test @DisplayName("no CRF is evaluated twice")
    void noRepeats() {
        List<Integer> calls = new ArrayList<>();
        QualitySearch.search(20, 16, 23, 5, 95.0, 85.0, model(97.5, 1.3, 4, calls));
        assertThat(calls).doesNotHaveDuplicates();
    }
}
