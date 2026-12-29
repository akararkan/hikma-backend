package ak.dev.nibras.app.moderation.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Table-driven coverage of spec §6: every row of the §6.2 sexual matrix, the §6.3 bands, the §6.5 rules, and the
 * "a missing answer is never an approval" invariant. Pure — no Spring, no model, no images (rule 4: no harmful data).
 */
class FusionPolicyEvaluatorTest {

    // One representative score per band for each model (defaults: first 0.20/0.50/0.80, sg2 0.30/0.60/0.85).
    static final double F_L = 0.05, F_U = 0.35, F_H = 0.65, F_VH = 0.90;
    static final double S_L = 0.10, S_U = 0.45, S_H = 0.70, S_VH = 0.95;

    static double f(String b) { return switch (b) { case "L" -> F_L; case "U" -> F_U; case "H" -> F_H; default -> F_VH; }; }
    static double s(String b) { return switch (b) { case "L" -> S_L; case "U" -> S_U; case "H" -> S_H; default -> S_VH; }; }

    static Map<Category, Double> sg2(double sexual, double dangerous, double violence) {
        Map<Category, Double> m = new EnumMap<>(Category.class);
        m.put(Category.SEXUAL, sexual); m.put(Category.DANGEROUS, dangerous); m.put(Category.VIOLENCE, violence);
        return m;
    }

    static FusionDecision eval(String surface, Double first, Map<Category, Double> sg, boolean required, FusionConfig cfg) {
        return FusionPolicyEvaluator.evaluate(FusionInput.image(surface, first, sg, required), cfg);
    }

    static FusionDecision sexual(String fb, String sb, FusionConfig cfg) {
        return eval("post-media", f(fb), sg2(s(sb), S_L, S_L), false, cfg);
    }

    // ═════════ §6.2 — every row, default surface rule ═════════════════════

    static Stream<Arguments> sexualMatrix() {
        return Stream.of(
                //   first, sg2, expected outcome, expected priority, rule prefix
                Arguments.of("L", "L", Outcome.APPROVED, ReviewPriority.NORMAL, "S1_LOW_LOW"),
                Arguments.of("L", "U", Outcome.APPROVED, ReviewPriority.NORMAL, "S2_LOW_UNCERTAIN_APPROVED"),
                Arguments.of("L", "H", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S3_LOW_HIGH"),
                Arguments.of("L", "VH", Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S3_LOW_VERYHIGH"),
                Arguments.of("U", "L", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S4_UNCERTAIN_LOW"),
                Arguments.of("U", "U", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S4_UNCERTAIN_UNCERTAIN"),
                Arguments.of("U", "H", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S4_UNCERTAIN_HIGH"),
                Arguments.of("U", "VH", Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S4_UNCERTAIN_VERY_HIGH"),
                Arguments.of("H", "L", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S5_HIGH_LOW"),
                Arguments.of("H", "U", Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S5_HIGH_UNCERTAIN"),
                Arguments.of("H", "H", Outcome.REVIEW_REQUIRED, ReviewPriority.TOP, "S6_HIGH_HIGH_REVIEW"),
                Arguments.of("H", "VH", Outcome.REVIEW_REQUIRED, ReviewPriority.TOP, "S6_HIGH_HIGH_REVIEW"),
                Arguments.of("VH", "L", Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S8_VERYHIGH_LOW"),
                Arguments.of("VH", "U", Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S8_VERYHIGH_UNCERTAIN"),
                Arguments.of("VH", "H", Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S8_VERYHIGH_HIGH"),
                Arguments.of("VH", "VH", Outcome.REJECTED, ReviewPriority.TOP, "S7_VERYHIGH_VERYHIGH_REJECT"));
    }

    @ParameterizedTest(name = "first={0} sg2={1} → {2}/{3}")
    @MethodSource("sexualMatrix")
    void sexualMatrixDefaults(String fb, String sb, Outcome outcome, ReviewPriority priority, String rulePrefix) {
        FusionDecision d = sexual(fb, sb, FusionConfig.defaults());
        assertEquals(outcome, d.outcome(), d.reasons().toString());
        assertEquals(priority, d.priority());
        assertTrue(d.ruleFired().startsWith(rulePrefix), "rule was " + d.ruleFired());
        assertEquals(1, d.fusionVersion());
    }

    @Test
    void lowUncertainBecomesReviewWhenTheSurfaceDoesNotAllowIt() {
        FusionConfig cfg = new FusionConfig(1, null, null, SurfaceRule.defaults().withApproveLowUncertain(false), Map.of(), null, Set.of());
        FusionDecision d = sexual("L", "U", cfg);
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals("S2_LOW_UNCERTAIN_REVIEW", d.ruleFired());
        assertTrue(d.softDisagreement());
    }

    @Test
    void secondOpinionClearsUncertainOnlyWhenTheSurfaceEnablesIt() {
        assertEquals(Outcome.REVIEW_REQUIRED, sexual("U", "L", FusionConfig.defaults()).outcome());
        FusionConfig cfg = new FusionConfig(1, null, null, SurfaceRule.defaults(),
                Map.of("post-media", SurfaceRule.defaults().withCanClearUncertain(true)), null, Set.of());
        FusionDecision d = sexual("U", "L", cfg);
        assertEquals(Outcome.APPROVED, d.outcome());
        assertEquals("S4_UNCERTAIN_LOW_CLEARED", d.ruleFired());
        // …but never on avatars, which keep the default (the spec forbids it there)
        assertEquals(Outcome.REVIEW_REQUIRED, eval("avatar", F_U, sg2(S_L, S_L, S_L), true, cfg).outcome());
    }

    @Test
    void highHighRejectsOnlyWhereTheSurfaceOptsIn() {
        FusionConfig cfg = new FusionConfig(1, null, null, SurfaceRule.defaults(),
                Map.of("post-media", SurfaceRule.defaults().withAutoRejectOnHighHigh(true)), null, Set.of());
        assertEquals(Outcome.REJECTED, sexual("H", "H", cfg).outcome());
        assertEquals(Outcome.REVIEW_REQUIRED, sexual("H", "H", FusionConfig.defaults()).outcome());
        // a HIGH + LOW disagreement never rejects, even where HIGH+HIGH does
        assertEquals(Outcome.REVIEW_REQUIRED, sexual("H", "L", cfg).outcome());
    }

    @Test
    void agreementAndSoftDisagreementAreRecorded() {
        assertEquals(Boolean.TRUE, sexual("L", "L", FusionConfig.defaults()).modelsAgree());
        assertEquals(Boolean.TRUE, sexual("H", "VH", FusionConfig.defaults()).modelsAgree());
        FusionDecision miss = sexual("L", "H", FusionConfig.defaults());
        assertEquals(Boolean.FALSE, miss.modelsAgree());
        assertTrue(miss.reasons().contains("MODELS_DISAGREE"));
        assertFalse(miss.softDisagreement());
        assertTrue(sexual("L", "U", FusionConfig.defaults()).softDisagreement());
    }

    // ═════════ band edges ══════════════════════════════════════════════════

    @Test
    void bandEdgesAreInclusiveOnTheLowerBound() {
        Thresholds t = new Thresholds(0.30, 0.60, 0.85);
        assertEquals(Band.LOW, t.band(0.2999));
        assertEquals(Band.UNCERTAIN, t.band(0.30));
        assertEquals(Band.HIGH, t.band(0.60));
        assertEquals(Band.VERY_HIGH, t.band(0.85));
        assertEquals(Band.VERY_HIGH, t.band(1.0));
        assertThrows(IllegalArgumentException.class, () -> new Thresholds(0.6, 0.3, 0.9));
        assertThrows(IllegalArgumentException.class, () -> new Thresholds(0.1, 0.5, 1.2));
    }

    @Test
    void thresholdsCanBeCalibratedPerSurfaceAndPerCategory() {
        SurfaceRule strict = new SurfaceRule(false, true, false, CategoryAction.ALLOW, false,
                new Thresholds(0.05, 0.10, 0.20), Map.of(Category.VIOLENCE, new Thresholds(0.10, 0.20, 0.30)));
        FusionConfig cfg = new FusionConfig(1, null, null, SurfaceRule.defaults(), Map.of("story", strict), null, Set.of());
        // 0.25 violence is LOW on a default surface but HIGH on the calibrated one
        assertEquals(Outcome.APPROVED, eval("post-media", F_L, sg2(S_L, S_L, 0.25), false, cfg).outcome());
        assertEquals(Outcome.REVIEW_REQUIRED, eval("story", 0.01, sg2(S_L, S_L, 0.25), false, cfg).outcome());
    }

    // ═════════ §6.3 — violence/gore and dangerous content ══════════════════

    static Stream<Arguments> otherCategories() {
        Stream.Builder<Arguments> b = Stream.builder();
        for (Category c : List.of(Category.VIOLENCE, Category.DANGEROUS)) {
            b.add(Arguments.of(c, S_L, Outcome.APPROVED, ReviewPriority.NORMAL));
            b.add(Arguments.of(c, S_U, Outcome.APPROVED, ReviewPriority.NORMAL));           // allow (default)
            b.add(Arguments.of(c, S_H, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL));
            b.add(Arguments.of(c, S_VH, Outcome.REVIEW_REQUIRED, ReviewPriority.TOP));       // top priority, NEVER auto-rejected
        }
        return b.build();
    }

    @ParameterizedTest(name = "{0} score {1} → {2}/{3}")
    @MethodSource("otherCategories")
    void violenceAndDangerousBands(Category c, double score, Outcome outcome, ReviewPriority priority) {
        Map<Category, Double> sg = sg2(S_L, c == Category.DANGEROUS ? score : S_L, c == Category.VIOLENCE ? score : S_L);
        FusionDecision d = eval("post-media", F_L, sg, false, FusionConfig.defaults());
        assertEquals(outcome, d.outcome(), d.reasons().toString());
        assertEquals(priority, d.priority());
        if (outcome != Outcome.APPROVED) assertEquals(List.of(c), d.triggered());
    }

    @Test
    void uncertainViolenceCanBeReviewedOnHighVisibilitySurfaces() {
        FusionConfig cfg = new FusionConfig(1, null, null, SurfaceRule.defaults(),
                Map.of("avatar", SurfaceRule.defaults().withUncertainOtherAction(CategoryAction.REVIEW)), null, Set.of());
        assertEquals(Outcome.REVIEW_REQUIRED, eval("avatar", F_L, sg2(S_L, S_L, S_U), true, cfg).outcome());
        assertEquals(Outcome.APPROVED, eval("post-media", F_L, sg2(S_L, S_L, S_U), false, cfg).outcome());
    }

    @Test
    void autoRejectNeedsBothTheMatrixCellAndTheOwnerOptIn() {
        // BLOCK in the matrix without the category in auto-reject ⇒ the configuration is invalid (startup fails)
        Map<Category, Map<Band, CategoryAction>> m = Map.of(Category.VIOLENCE, Map.of(Band.VERY_HIGH, CategoryAction.BLOCK));
        assertThrows(IllegalArgumentException.class, () -> new FusionConfig(1, null, null, null, null, m, Set.of()));
        FusionConfig ok = new FusionConfig(1, null, null, null, null, m, Set.of(Category.VIOLENCE));
        FusionDecision d = eval("post-media", F_L, sg2(S_L, S_L, S_VH), false, ok);
        assertEquals(Outcome.REJECTED, d.outcome());
        // dangerous content is still review-only
        assertEquals(Outcome.REVIEW_REQUIRED, eval("post-media", F_L, sg2(S_L, S_VH, S_L), false, ok).outcome());
        assertThrows(IllegalArgumentException.class, () -> new FusionConfig(1, null, null, null, null,
                Map.of(Category.VIOLENCE, Map.of(Band.LOW, CategoryAction.REVIEW)), Set.of()));
    }

    // ═════════ §6.5 — rules that always apply ═════════════════════════════

    @Test
    void mostSevereOutcomeAcrossCategoriesWinsAndAllTriggersAreReported() {
        // sexual is clean, violence needs review, dangerous very high
        FusionDecision d = eval("post-media", F_L, sg2(S_L, S_VH, S_H), false, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals(ReviewPriority.TOP, d.priority());
        assertEquals(Set.of(Category.DANGEROUS, Category.VIOLENCE), Set.copyOf(d.triggered()));
        // sexual auto-reject beats a violence review
        FusionDecision rej = eval("post-media", F_VH, sg2(S_VH, S_L, S_H), false, FusionConfig.defaults());
        assertEquals(Outcome.REJECTED, rej.outcome());
        assertTrue(rej.triggered().containsAll(List.of(Category.SEXUAL, Category.VIOLENCE)));
    }

    @Test
    void carouselIsApprovedOnlyWhenEveryItemIsApproved() {
        FusionDecision ok = sexual("L", "L", FusionConfig.defaults());
        FusionDecision flagged = sexual("L", "H", FusionConfig.defaults());
        FusionDecision rejected = sexual("VH", "VH", FusionConfig.defaults());
        assertEquals(Outcome.APPROVED, FusionPolicyEvaluator.combine(List.of(ok, ok, ok)).outcome());
        assertEquals(Outcome.REVIEW_REQUIRED, FusionPolicyEvaluator.combine(List.of(ok, flagged, ok)).outcome());
        FusionDecision all = FusionPolicyEvaluator.combine(List.of(ok, flagged, rejected));
        assertEquals(Outcome.REJECTED, all.outcome());
        assertEquals(Boolean.FALSE, all.modelsAgree());
        assertThrows(IllegalArgumentException.class, () -> FusionPolicyEvaluator.combine(List.of()));
    }

    // ═════════ failure invariants: a missing answer is NEVER an approval ═══

    @Test
    void requiredSecondOpinionMissingIsReviewNotApproval() {
        FusionDecision d = eval("avatar", F_L, null, true, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals("SG2_REQUIRED_UNAVAILABLE", d.ruleFired());
        assertTrue(d.reasons().contains("SG2_REQUIRED_MISSING"));
        assertNull(d.modelsAgree());
    }

    @Test
    void firstModelMissingIsNeverAnApprovalEvenWhenTheSecondIsClean() {
        FusionDecision d = eval("post-media", null, sg2(S_L, S_L, S_L), false, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals("FIRST_MODEL_UNAVAILABLE", d.ruleFired());
        assertEquals(ReviewPriority.HIGH, eval("post-media", null, sg2(S_VH, S_L, S_L), false, FusionConfig.defaults()).priority());
    }

    @Test
    void noModelAnsweredIsReview() {
        assertEquals(Outcome.REVIEW_REQUIRED, eval("post-media", null, null, false, FusionConfig.defaults()).outcome());
    }

    @Test
    void aMissingCategoryScoreIsReviewNotZero() {
        Map<Category, Double> partial = new EnumMap<>(Category.class);
        partial.put(Category.SEXUAL, S_L);
        partial.put(Category.DANGEROUS, S_L);   // VIOLENCE absent from the response
        FusionDecision d = eval("post-media", F_L, partial, false, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertTrue(d.reasons().stream().anyMatch(r -> r.contains("CATEGORY_SCORE_MISSING")));
    }

    @Test
    void singleModelDecisionsCanClearOrEscalateButNeverReject() {
        FusionConfig c = FusionConfig.defaults();
        assertEquals(Outcome.APPROVED, eval("post-media", F_L, null, false, c).outcome());
        assertEquals(Outcome.REVIEW_REQUIRED, eval("post-media", F_U, null, false, c).outcome());
        FusionDecision vh = eval("post-media", F_VH, null, false, c);
        assertEquals(Outcome.REVIEW_REQUIRED, vh.outcome());
        assertEquals(ReviewPriority.HIGH, vh.priority());
        // …and the second model alone cannot reject either (first model missing)
        assertNotEquals(Outcome.REJECTED, eval("post-media", null, sg2(S_VH, S_VH, S_VH), false, c).outcome());
    }

    // ═════════ video semantics (§7.5) ═════════════════════════════════════

    @Test
    void reducedCoverageOnARequiredSurfaceIsReview() {
        FusionInput in = new FusionInput("research-promo-thumb", F_L, sg2(S_L, S_L, S_L), sg2(S_L, S_L, S_L), true, false);
        FusionDecision d = FusionPolicyEvaluator.evaluate(in, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertTrue(d.reasons().contains("REDUCED_COVERAGE"));
        // not required ⇒ incomplete coverage alone does not block
        assertEquals(Outcome.APPROVED, FusionPolicyEvaluator.evaluate(
                new FusionInput("post-media", F_L, sg2(S_L, S_L, S_L), sg2(S_L, S_L, S_L), false, false), FusionConfig.defaults()).outcome());
    }

    @Test
    void aSingleSpikeGoesToReviewAndIsNeverAnAutoRejection() {
        // sustained (K-th highest) is low, but one frame reached VERY_HIGH violence
        FusionInput in = new FusionInput("post-media", F_L, sg2(S_L, S_L, S_L), sg2(S_L, S_L, S_VH), false, true);
        FusionDecision d = FusionPolicyEvaluator.evaluate(in, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertTrue(d.reasons().stream().anyMatch(r -> r.contains("SG2_SINGLE_SPIKE")));
        FusionInput sexSpike = new FusionInput("post-media", F_L, sg2(S_L, S_L, S_L), sg2(S_VH, S_L, S_L), false, true);
        FusionDecision sd = FusionPolicyEvaluator.evaluate(sexSpike, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, sd.outcome());
        assertNotEquals(Outcome.REJECTED, sd.outcome());
    }

    @Test
    void sustainedHighViolenceIsReviewedNotSpiked() {
        FusionInput in = new FusionInput("post-media", F_L, sg2(S_L, S_L, S_H), sg2(S_L, S_L, S_VH), false, true);
        FusionDecision d = FusionPolicyEvaluator.evaluate(in, FusionConfig.defaults());
        assertEquals(Outcome.REVIEW_REQUIRED, d.outcome());
        assertEquals("CAT_REVIEW_HIGH", d.assessments().get(2).rule());
    }

    @Test
    void decisionsAreDeterministicAndSerialisable() {
        FusionDecision a = sexual("H", "H", FusionConfig.defaults());
        FusionDecision b = sexual("H", "H", FusionConfig.defaults());
        assertEquals(a, b);
        assertEquals("REVIEW_REQUIRED", a.toMap().get("outcome"));
        assertNotNull(FusionConfig.defaults().describe("avatar").get("first"));
    }
}
