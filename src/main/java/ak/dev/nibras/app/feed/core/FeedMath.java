package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

import java.time.Duration;
import java.time.Instant;

/**
 * The closed-form pieces of the feed spec, as pure functions so that every
 * formula in the document can be unit-tested against its written definition.
 */
public final class FeedMath {

    private FeedMath() { }

    public static double sigmoid(double x) { return 1.0 / (1.0 + Math.exp(-x)); }

    /** {@code 2^(-age/H)} — social action decay (§3.7). */
    public static double halfLifeDecay(double ageHours, double halfLifeHours) {
        if (halfLifeHours <= 0) return 0;
        return Math.pow(2.0, -Math.max(0, ageHours) / halfLifeHours);
    }

    /** {@code F(t) = exp(-lambda t)}, {@code lambda = ln2 / halfLife} (§11). */
    public static double freshness(double ageHours, double halfLifeHours) {
        if (halfLifeHours <= 0) return 0;
        return Math.exp(-(Math.log(2) / halfLifeHours) * Math.max(0, ageHours));
    }

    /** Freshness with a floor — evergreen education and research never reaches zero (§11). */
    public static double freshnessFloored(double ageHours, double halfLifeHours, double floor) {
        return Math.max(floor, freshness(ageHours, halfLifeHours));
    }

    /** {@code SocialBoost = 1 - exp(-SocialRaw / tau)}: saturating, range 0..1 (§3.7). */
    public static double socialBoost(double socialRaw, double tau) {
        if (socialRaw <= 0) return 0;
        return 1.0 - Math.exp(-socialRaw / Math.max(1e-9, tau));
    }

    /** {@code (events + alpha * prior) / (impressions + alpha)} (§10). */
    public static double smoothedRate(double events, double impressions, double prior, double alpha) {
        return (Math.max(0, events) + alpha * prior) / (Math.max(0, impressions) + alpha);
    }

    /** Wilson lower confidence bound of a proportion; the gate used to promote a test-pool Reel. */
    public static double wilsonLower(double successes, double n, double z) {
        if (n <= 0) return 0;
        double p = Math.min(1.0, Math.max(0.0, successes / n));
        double z2 = z * z;
        double denom = 1 + z2 / n;
        double centre = p + z2 / (2 * n);
        double margin = z * Math.sqrt((p * (1 - p) + z2 / (4 * n)) / n);
        return Math.max(0, (centre - margin) / denom);
    }

    /** Wilson upper bound — used when deciding to *explore* rather than demote (§10). */
    public static double wilsonUpper(double successes, double n, double z) {
        if (n <= 0) return 1;
        double p = Math.min(1.0, Math.max(0.0, successes / n));
        double z2 = z * z;
        double denom = 1 + z2 / n;
        double centre = p + z2 / (2 * n);
        double margin = z * Math.sqrt((p * (1 - p) + z2 / (4 * n)) / n);
        return Math.min(1, (centre + margin) / denom);
    }

    public static double ageHours(Instant then, Instant now) {
        if (then == null) return 0;
        return Math.max(0, Duration.between(then, now).toMillis() / 3_600_000.0);
    }

    public static double clamp01(double v) { return v < 0 ? 0 : (v > 1 ? 1 : v); }

    /** Social window W by content class (§3.6.1). */
    public static int windowHours(FeedProperties.Social p, ContentClass c) {
        return switch (c) {
            case RESEARCH, EVERGREEN -> p.getWindowHoursResearch();
            case BREAKING -> p.getWindowHoursBreaking();
            default -> p.getWindowHoursGeneral();
        };
    }

    /** Social half-life H by content class (§3.7). */
    public static double socialHalfLifeHours(FeedProperties.Social p, ContentClass c) {
        return (c == ContentClass.RESEARCH || c == ContentClass.EVERGREEN)
                ? p.getHalfLifeHoursEvergreen() : p.getHalfLifeHoursGeneral();
    }

    /** Duration bucket label used to remove length bias (§14.4). */
    public static String durationBucket(long durationMs, java.util.List<Integer> upperBoundsSec) {
        long sec = durationMs / 1000;
        int prev = 0;
        for (int upper : upperBoundsSec) {
            if (sec <= upper) return prev + "-" + upper;
            prev = upper;
        }
        return prev + "+";
    }

    /**
     * RelStrength(u, a) = sigmoid(b0 + b1·is_mutual + b2·ln(1+out) + b3·ln(1+in) + b4·ln(1+visits)
     *                              + b5·shared_communities_norm + b6·mutual_connections_norm)   (§3.2)
     */
    public static double relStrength(FeedProperties.Social p, boolean mutual, double outInteractions,
                                     double inInteractions, double profileVisits,
                                     double sharedCommunitiesNorm, double mutualConnectionsNorm) {
        double z = p.getB0()
                + p.getBMutual() * (mutual ? 1 : 0)
                + p.getBOut() * Math.log1p(Math.max(0, outInteractions))
                + p.getBIn() * Math.log1p(Math.max(0, inInteractions))
                + p.getBVisits() * Math.log1p(Math.max(0, profileVisits))
                + p.getBCommunities() * clamp01(sharedCommunitiesNorm)
                + p.getBMutualConnections() * clamp01(mutualConnectionsNorm);
        return sigmoid(z);
    }
}
