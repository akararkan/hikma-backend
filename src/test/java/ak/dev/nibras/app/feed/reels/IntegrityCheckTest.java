package ak.dev.nibras.app.feed.reels;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class IntegrityCheckTest {

    private final Instant now = Instant.now();

    @Test @DisplayName("accounts younger than 24h and event floods are untrusted")
    void trust() {
        assertThat(IntegrityCheck.trusted(now.minus(Duration.ofDays(30)), 10, now)).isTrue();
        assertThat(IntegrityCheck.trusted(now.minus(Duration.ofHours(2)), 10, now)).isFalse();
        assertThat(IntegrityCheck.trusted(now.minus(Duration.ofDays(30)), 500, now)).isFalse();
    }

    @Test @DisplayName("young accounts count below stage 3, are discarded from stage 3; floods always")
    void discard() {
        assertThat(IntegrityCheck.discard(false, false, 1)).isFalse();
        assertThat(IntegrityCheck.discard(false, false, 3)).isTrue();
        assertThat(IntegrityCheck.discard(true, false, 3)).isFalse();
        assertThat(IntegrityCheck.discard(true, true, 1)).isTrue();
    }

    @Test @DisplayName("coordination hint: mostly brand-new accounts, or one account supplying a quarter of the views")
    void coordination() {
        assertThat(IntegrityCheck.coordinated(1000, 700, 5)).isEqualTo("INTEGRITY_YOUNG_ACCOUNTS");
        assertThat(IntegrityCheck.coordinated(1000, 10, 400)).isEqualTo("INTEGRITY_SINGLE_ACCOUNT");
        assertThat(IntegrityCheck.coordinated(1000, 100, 5)).isNull();
        assertThat(IntegrityCheck.coordinated(10, 10, 10)).isNull();       // too few views to judge
    }
}
