package ak.dev.nibras.app.moderation.safety;

/**
 * Band edges for one model and category: {@code score < uncertain} is LOW, {@code [uncertain, high)} UNCERTAIN,
 * {@code [high, veryHigh)} HIGH, {@code >= veryHigh} VERY_HIGH. Starting values are uncalibrated hypotheses
 * (spec rule 5) — they are configuration and must be calibrated per surface on real data before production.
 */
public record Thresholds(double uncertain, double high, double veryHigh) {

    public Thresholds {
        if (!(0 <= uncertain && uncertain < high && high < veryHigh && veryHigh <= 1.0)) {
            throw new IllegalArgumentException(
                    "thresholds must satisfy 0 <= uncertain < high < veryHigh <= 1 (got %s/%s/%s)".formatted(uncertain, high, veryHigh));
        }
    }

    public Band band(double score) {
        if (score >= veryHigh) return Band.VERY_HIGH;
        if (score >= high) return Band.HIGH;
        if (score >= uncertain) return Band.UNCERTAIN;
        return Band.LOW;
    }
}
