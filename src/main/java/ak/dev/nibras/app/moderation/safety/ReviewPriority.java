package ak.dev.nibras.app.moderation.safety;

public enum ReviewPriority {
    NORMAL, HIGH, TOP;

    public static ReviewPriority max(ReviewPriority a, ReviewPriority b) { return a.ordinal() >= b.ordinal() ? a : b; }
}
