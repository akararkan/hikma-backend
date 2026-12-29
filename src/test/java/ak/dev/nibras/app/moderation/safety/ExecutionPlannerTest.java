package ak.dev.nibras.app.moderation.safety;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Spec §5: which models run on which surface in each mode. */
class ExecutionPlannerTest {

    private static ShieldGemmaProperties props(SafetyMode mode) {
        ShieldGemmaProperties p = new ShieldGemmaProperties();
        p.setEnabled(true);
        p.setMode(mode);
        p.setApiKey("k");
        return p;
    }

    private static ExecutionPlan plan(SafetyMode m, String surface, Band first, boolean reported, double roll) {
        return ExecutionPlanner.plan(m, surface, first, reported, roll, props(m));
    }

    @Test
    void offAndDisabledNeverRunAnything() {
        assertFalse(plan(SafetyMode.OFF, "avatar", Band.HIGH, true, 0).runSg2());
        ShieldGemmaProperties disabled = props(SafetyMode.FULL);
        disabled.setEnabled(false);
        assertFalse(ExecutionPlanner.plan(SafetyMode.FULL, "avatar", Band.LOW, false, 0, disabled).runSg2());
    }

    @Test
    void shadowCollectsDataButNeverEnforcesRequiresOrHolds() {
        ExecutionPlan p = plan(SafetyMode.SHADOW, "avatar", Band.LOW, false, 0.5);
        assertTrue(p.runSg2());
        assertFalse(p.enforcing());
        assertFalse(p.sg2Required());
        assertFalse(p.holdUntilScanned());     // an avatar in SHADOW is NOT hidden while scanned
    }

    @Test
    void shadowHonoursTheSampleRate() {
        ShieldGemmaProperties p = props(SafetyMode.SHADOW);
        p.setShadowSampleRate(0.25);
        assertTrue(ExecutionPlanner.plan(SafetyMode.SHADOW, "post-media", null, false, 0.10, p).runSg2());
        assertFalse(ExecutionPlanner.plan(SafetyMode.SHADOW, "post-media", null, false, 0.60, p).runSg2());
    }

    @Test
    void skippedSurfacesAreNeverScanned() {
        for (SafetyMode m : new SafetyMode[]{SafetyMode.SHADOW, SafetyMode.ESCALATION, SafetyMode.FULL}) {
            assertFalse(plan(m, "chat-media", Band.VERY_HIGH, true, 0).runSg2(), m + " must not scan private chat media");
        }
    }

    @Test
    void escalationRunsOnRequiredSurfacesReportedItemsUncertainPlusAndASample() {
        ExecutionPlan avatar = plan(SafetyMode.ESCALATION, "avatar", Band.LOW, false, 0.99);
        assertTrue(avatar.runSg2() && avatar.sg2Required() && avatar.holdUntilScanned() && avatar.enforcing());
        ExecutionPlan reported = plan(SafetyMode.ESCALATION, "post-media", Band.LOW, true, 0.99);
        assertTrue(reported.runSg2() && reported.sg2Required());
        assertFalse(reported.holdUntilScanned(), "a reported item is already live: re-checked, not hidden while scanning");
        assertTrue(plan(SafetyMode.ESCALATION, "post-media", Band.UNCERTAIN, false, 0.99).runSg2());
        assertTrue(plan(SafetyMode.ESCALATION, "post-media", Band.HIGH, false, 0.99).runSg2());
        ExecutionPlan sample = plan(SafetyMode.ESCALATION, "post-media", Band.LOW, false, 0.01);
        assertTrue(sample.runSg2());
        assertEquals("MONITORING_SAMPLE", sample.reason());
        ExecutionPlan none = plan(SafetyMode.ESCALATION, "post-media", Band.LOW, false, 0.50);
        assertFalse(none.runSg2());
        assertEquals("ESCALATION_NOT_NEEDED", none.reason());
    }

    @Test
    void escalationMissesAViolentImageTheFirstModelCalledCleanExceptBySample() {
        // The documented coverage gap of ESCALATION (spec §5.1): only FULL scans everything.
        assertFalse(plan(SafetyMode.ESCALATION, "post-media", Band.LOW, false, 0.9).runSg2());
        assertTrue(plan(SafetyMode.FULL, "post-media", Band.LOW, false, 0.9).runSg2());
    }

    @Test
    void fullRunsEverywhereAndRequiresOnlyRequiredSurfacesAndReports() {
        assertTrue(plan(SafetyMode.FULL, "post-media", Band.LOW, false, 0.99).runSg2());
        assertFalse(plan(SafetyMode.FULL, "post-media", Band.LOW, false, 0.99).sg2Required());
        assertTrue(plan(SafetyMode.FULL, "avatar", Band.LOW, false, 0.99).sg2Required());
        assertTrue(plan(SafetyMode.FULL, "profile-cover", null, false, 0.99).holdUntilScanned());
        assertTrue(plan(SafetyMode.FULL, "story", null, true, 0.99).sg2Required());
    }

    @Test
    void firstModelVeryHighSkipsTheSecondOpinionOnlyWhereNotRequired() {
        ExecutionPlan skip = plan(SafetyMode.FULL, "post-media", Band.VERY_HIGH, false, 0);
        assertFalse(skip.runSg2());
        assertEquals("FIRST_VERY_HIGH_SKIPS_SG2", skip.reason());
        assertTrue(plan(SafetyMode.FULL, "avatar", Band.VERY_HIGH, false, 0).runSg2(), "required surfaces always run both");
        ShieldGemmaProperties p = props(SafetyMode.FULL);
        p.setSkipWhenFirstVeryHigh(false);
        assertTrue(ExecutionPlanner.plan(SafetyMode.FULL, "post-media", Band.VERY_HIGH, false, 0, p).runSg2());
    }
}
