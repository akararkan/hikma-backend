package ak.dev.nibras.app.moderation.safety;

/**
 * Pure planner for spec §5: given the mode, the surface and what the first model already said, which models
 * run? Randomness is injected ({@code roll} in [0,1)) so the plan is deterministic under test.
 *
 * <pre>
 * OFF         nothing
 * SHADOW      sg2 on {@code shadow-sample-rate} of items; stored only; never required, never holds
 * ESCALATION  sg2 on required surfaces, reported items, first model UNCERTAIN+, and a monitoring sample
 * FULL        sg2 on every scanned item (required surfaces / reported items are additionally REQUIRED)
 * </pre>
 *
 * Only FULL covers violence / dangerous content completely — ESCALATION never sees a violent image the first
 * model scores as clean, except by the monitoring sample.
 */
public final class ExecutionPlanner {

    private ExecutionPlanner() { }

    /**
     * @param firstBand the first model's band for this item, or null when it has not answered (yet)
     * @param roll      uniform random in [0,1)
     */
    public static ExecutionPlan plan(SafetyMode mode, String surface, Band firstBand, boolean reported,
                                     double roll, ShieldGemmaProperties p) {
        if (mode == null || mode == SafetyMode.OFF || !p.isEnabled()) {
            return new ExecutionPlan(false, false, false, false, "OFF");
        }
        if (p.surfaceSkipped(surface)) {
            return new ExecutionPlan(false, false, false, false, "SURFACE_SKIPPED");
        }
        boolean requiredSurface = p.surfaceRequired(surface);
        if (mode == SafetyMode.SHADOW) {
            return roll < p.getShadowSampleRate()
                    ? new ExecutionPlan(true, false, false, false, "SHADOW")
                    : new ExecutionPlan(false, false, false, false, "SHADOW_NOT_SAMPLED");
        }
        boolean enforcing = true;
        boolean required = requiredSurface || reported;
        boolean hold = requiredSurface;   // reported items are already live: re-checked, not hidden while scanning

        // The first model is so sure that a human decides regardless: save the GPU, except where the answer is required.
        if (p.isSkipWhenFirstVeryHigh() && firstBand == Band.VERY_HIGH && !required) {
            return new ExecutionPlan(false, false, enforcing, false, "FIRST_VERY_HIGH_SKIPS_SG2");
        }
        if (mode == SafetyMode.FULL) {
            return new ExecutionPlan(true, required, enforcing, hold, requiredSurface ? "REQUIRED_SURFACE" : reported ? "REPORTED" : "FULL");
        }
        // ESCALATION
        if (requiredSurface) return new ExecutionPlan(true, true, enforcing, hold, "REQUIRED_SURFACE");
        if (reported) return new ExecutionPlan(true, true, enforcing, false, "REPORTED");
        if (firstBand != null && firstBand.atLeast(Band.UNCERTAIN)) {
            return new ExecutionPlan(true, false, enforcing, false, "FIRST_" + firstBand.name());
        }
        if (roll < p.getMonitoringSampleRate()) return new ExecutionPlan(true, false, enforcing, false, "MONITORING_SAMPLE");
        return new ExecutionPlan(false, false, enforcing, false, "ESCALATION_NOT_NEEDED");
    }
}
