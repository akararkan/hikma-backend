package ak.dev.nibras.app.moderation.safety;

/** Spec §5.1. Only FULL gives complete violence/gore and dangerous-content coverage. */
public enum SafetyMode {
    /** Only the first model; the layer is inert. */
    OFF,
    /** ShieldGemma 2 runs and its results are stored; they never change a decision or hide anything. */
    SHADOW,
    /** ShieldGemma 2 runs on required surfaces, reported items, the first model's uncertain+ band and a monitoring sample. */
    ESCALATION,
    /** ShieldGemma 2 runs on every scanned image / selected video frames and affects decisions. */
    FULL;

    /** Does this mode change visibility / decisions (as opposed to only collecting data)? */
    public boolean enforcing() { return this == ESCALATION || this == FULL; }
}
