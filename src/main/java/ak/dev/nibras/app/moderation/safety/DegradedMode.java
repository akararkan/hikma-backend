package ak.dev.nibras.app.moderation.safety;

/** Spec §5.4 — what happens when ShieldGemma 2 is unavailable. Neither value ever approves an item because a model failed. */
public enum DegradedMode {
    /** Items that need the second opinion stay hidden and retry with back-off. */
    HOLD,
    /** Decide with the first model only, but items that required ShieldGemma 2 go to REVIEW_REQUIRED, never APPROVED. */
    OPENNSFW_ONLY
}
