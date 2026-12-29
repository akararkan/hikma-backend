package ak.dev.nibras.app.moderation.safety;

/** Score band of one model on one category (spec §6.1). Scores are never compared across models — only to their own bands. */
public enum Band {
    LOW, UNCERTAIN, HIGH, VERY_HIGH;

    public boolean atLeast(Band other) { return ordinal() >= other.ordinal(); }
    public static Band max(Band a, Band b) { return a.ordinal() >= b.ordinal() ? a : b; }
}
