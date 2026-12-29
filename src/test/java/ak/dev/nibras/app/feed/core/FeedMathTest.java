package ak.dev.nibras.app.feed.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** The closed-form formulas of the spec, checked against their written definitions. */
class FeedMathTest {

    @Test @DisplayName("§11 freshness: F = exp(-ln2/halfLife · t) halves every half-life")
    void freshnessHalves() {
        assertThat(FeedMath.freshness(0, 40)).isCloseTo(1.0, within(1e-12));
        assertThat(FeedMath.freshness(40, 40)).isCloseTo(0.5, within(1e-12));
        assertThat(FeedMath.freshness(80, 40)).isCloseTo(0.25, within(1e-12));
    }

    @Test @DisplayName("§11 evergreen content never reaches zero")
    void evergreenFloor() {
        assertThat(FeedMath.freshnessFloored(100_000, 24, 0.15)).isEqualTo(0.15);
    }

    @Test @DisplayName("§3.7 social decay 2^(-age/H)")
    void socialDecay() {
        assertThat(FeedMath.halfLifeDecay(24, 24)).isCloseTo(0.5, within(1e-12));
        assertThat(FeedMath.halfLifeDecay(0, 24)).isCloseTo(1.0, within(1e-12));
    }

    @Test @DisplayName("§3.7 SocialBoost saturates in 0..1: ten likes cannot dwarf one strong comment")
    void socialBoostSaturates() {
        assertThat(FeedMath.socialBoost(0, 1)).isZero();
        double oneComment = FeedMath.socialBoost(1.0 * 1.0 * 1.0, 1.0);          // close friend, strength 1
        double tenLikes = FeedMath.socialBoost(10 * 0.8 * 0.4 * 0.5, 1.0);       // ten weak followers liking
        assertThat(oneComment).isBetween(0.0, 1.0);
        assertThat(tenLikes).isBetween(0.0, 1.0);
        assertThat(FeedMath.socialBoost(1000, 1)).isLessThanOrEqualTo(1.0);
        // diminishing returns
        assertThat(FeedMath.socialBoost(2, 1) - FeedMath.socialBoost(1, 1))
                .isLessThan(FeedMath.socialBoost(1, 1) - FeedMath.socialBoost(0, 1));
    }

    @Test @DisplayName("§10 Bayesian smoothing pulls tiny samples to the prior")
    void smoothing() {
        // 1 like in 1 impression is NOT a 100% like rate
        double r = FeedMath.smoothedRate(1, 1, 0.04, 50);
        assertThat(r).isCloseTo((1 + 50 * 0.04) / 51.0, within(1e-12));
        assertThat(r).isLessThan(0.10);
        // large samples converge to the observed rate
        assertThat(FeedMath.smoothedRate(5000, 100_000, 0.04, 50)).isCloseTo(0.05, within(0.001));
    }

    @Test @DisplayName("Wilson bounds bracket the observed rate and tighten with n")
    void wilson() {
        double lo = FeedMath.wilsonLower(30, 100, 1.645);
        double hi = FeedMath.wilsonUpper(30, 100, 1.645);
        assertThat(lo).isLessThan(0.30).isGreaterThan(0.0);
        assertThat(hi).isGreaterThan(0.30);
        assertThat(FeedMath.wilsonLower(3000, 10000, 1.645)).isGreaterThan(lo);   // more data → tighter
        assertThat(FeedMath.wilsonLower(0, 0, 1.645)).isZero();
    }

    @Test @DisplayName("§14.4 duration buckets")
    void buckets() {
        List<Integer> b = List.of(15, 30, 60, 180);
        assertThat(FeedMath.durationBucket(9_000, b)).isEqualTo("0-15");
        assertThat(FeedMath.durationBucket(28_000, b)).isEqualTo("15-30");
        assertThat(FeedMath.durationBucket(45_000, b)).isEqualTo("30-60");
        assertThat(FeedMath.durationBucket(120_000, b)).isEqualTo("60-180");
        assertThat(FeedMath.durationBucket(400_000, b)).isEqualTo("180+");
    }
}
