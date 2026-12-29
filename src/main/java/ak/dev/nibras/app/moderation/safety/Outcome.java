package ak.dev.nibras.app.moderation.safety;

/** The fusion decision. Ordered by severity: the most severe outcome across categories wins (spec §6.5). */
public enum Outcome {
    APPROVED, REVIEW_REQUIRED, REJECTED;

    public static Outcome worse(Outcome a, Outcome b) { return a.ordinal() >= b.ordinal() ? a : b; }
}
