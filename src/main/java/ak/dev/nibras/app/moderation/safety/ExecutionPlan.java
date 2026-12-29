package ak.dev.nibras.app.moderation.safety;

import java.util.Map;

/**
 * Which models run on one item and why (spec §5), stored as {@code execution_plan} for audit.
 *
 * @param runSg2            ShieldGemma 2 is scheduled for this item
 * @param sg2Required       the item must not be approved without its answer
 * @param enforcing         the mode may change visibility / decisions (false in OFF and SHADOW)
 * @param holdUntilScanned  the asset stays hidden while PENDING (enforcing + required surface)
 * @param reason            machine-readable why ("REQUIRED_SURFACE", "FIRST_UNCERTAIN", "MONITORING_SAMPLE", …)
 */
public record ExecutionPlan(boolean runSg2, boolean sg2Required, boolean enforcing, boolean holdUntilScanned, String reason) {

    public Map<String, Object> toMap() {
        return Map.of("runSg2", runSg2, "sg2Required", sg2Required, "enforcing", enforcing,
                "holdUntilScanned", holdUntilScanned, "reason", reason);
    }
}
