package ak.dev.nibras.app.create.job;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BackoffTest {

    @Test
    void doublesEachAttemptWithoutJitterAtTheMiddle() {
        // random 0.5 -> jitter factor exactly 1.0
        assertThat(Backoff.delaySeconds(1, 5, 300, () -> 0.5)).isEqualTo(5);
        assertThat(Backoff.delaySeconds(2, 5, 300, () -> 0.5)).isEqualTo(10);
        assertThat(Backoff.delaySeconds(3, 5, 300, () -> 0.5)).isEqualTo(20);
        assertThat(Backoff.delaySeconds(4, 5, 300, () -> 0.5)).isEqualTo(40);
    }

    @Test
    void neverExceedsTheCap() {
        for (int attempt = 1; attempt <= 40; attempt++) {
            assertThat(Backoff.delaySeconds(attempt, 5, 300, () -> 0.999)).isLessThanOrEqualTo(300);
        }
        assertThat(Backoff.delaySeconds(30, 5, 300, () -> 1.0)).isEqualTo(300);
    }

    @Test
    void jitterStaysWithinAQuarterEitherWay() {
        long low = Backoff.delaySeconds(4, 5, 300, () -> 0.0);      // 40 * 0.75
        long high = Backoff.delaySeconds(4, 5, 300, () -> 1.0);     // 40 * 1.25
        assertThat(low).isEqualTo(30);
        assertThat(high).isEqualTo(50);
    }

    @Test
    void isAtLeastOneSecond() {
        assertThat(Backoff.delaySeconds(1, 1, 300, () -> 0.0)).isGreaterThanOrEqualTo(1);
        assertThat(Backoff.delaySeconds(0, 5, 300, () -> 0.5)).isEqualTo(5);       // attempt 0 is treated as the first
    }
}
