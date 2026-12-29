package ak.dev.nibras.app.moderation.safety;

import java.util.Map;

/**
 * Per-surface switches of the fusion policy (spec §6.2–6.4 "configurable" cells). Anything left null falls
 * back to the global threshold of {@link FusionConfig}.
 *
 * @param canClearUncertain       {@code sg2-can-clear-uncertain}: first model UNCERTAIN + ShieldGemma LOW ⇒ APPROVED.
 *                                Never on for avatars / covers by default.
 * @param approveLowUncertain     first LOW + ShieldGemma UNCERTAIN ⇒ APPROVED (true) or REVIEW_REQUIRED (false)
 * @param autoRejectOnHighHigh    HIGH + HIGH ⇒ REJECTED (true) or top-priority REVIEW_REQUIRED (false)
 * @param uncertainOtherAction    ALLOW or REVIEW for the UNCERTAIN band of violence / dangerous content on this
 *                                (high-visibility) surface
 * @param sg2Required             ShieldGemma 2 must answer before the item may be approved on this surface
 * @param firstThresholds         optional per-surface calibration of the first model
 * @param sg2Thresholds           optional per-surface calibration of ShieldGemma 2, by category
 */
public record SurfaceRule(boolean canClearUncertain,
                          boolean approveLowUncertain,
                          boolean autoRejectOnHighHigh,
                          CategoryAction uncertainOtherAction,
                          boolean sg2Required,
                          Thresholds firstThresholds,
                          Map<Category, Thresholds> sg2Thresholds) {

    public SurfaceRule {
        if (uncertainOtherAction == CategoryAction.BLOCK) {
            throw new IllegalArgumentException("uncertainOtherAction may be ALLOW or REVIEW, never BLOCK");
        }
        sg2Thresholds = sg2Thresholds == null ? Map.of() : Map.copyOf(sg2Thresholds);
    }

    /** The spec's defaults: second opinion may not clear uncertain, low+uncertain is approved, high+high goes to a human. */
    public static SurfaceRule defaults() {
        return new SurfaceRule(false, true, false, CategoryAction.ALLOW, false, null, Map.of());
    }

    public SurfaceRule withCanClearUncertain(boolean v) { return new SurfaceRule(v, approveLowUncertain, autoRejectOnHighHigh, uncertainOtherAction, sg2Required, firstThresholds, sg2Thresholds); }
    public SurfaceRule withApproveLowUncertain(boolean v) { return new SurfaceRule(canClearUncertain, v, autoRejectOnHighHigh, uncertainOtherAction, sg2Required, firstThresholds, sg2Thresholds); }
    public SurfaceRule withAutoRejectOnHighHigh(boolean v) { return new SurfaceRule(canClearUncertain, approveLowUncertain, v, uncertainOtherAction, sg2Required, firstThresholds, sg2Thresholds); }
    public SurfaceRule withUncertainOtherAction(CategoryAction v) { return new SurfaceRule(canClearUncertain, approveLowUncertain, autoRejectOnHighHigh, v, sg2Required, firstThresholds, sg2Thresholds); }
    public SurfaceRule withSg2Required(boolean v) { return new SurfaceRule(canClearUncertain, approveLowUncertain, autoRejectOnHighHigh, uncertainOtherAction, v, firstThresholds, sg2Thresholds); }
}
