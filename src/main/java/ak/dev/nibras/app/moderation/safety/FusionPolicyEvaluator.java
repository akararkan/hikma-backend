package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.moderation.safety.FusionDecision.CategoryAssessment;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Combines the first model and ShieldGemma 2 into ONE decision (spec §6). A <b>pure function</b>: no I/O, no
 * clock, no Spring — the same stored scores plus the same {@link FusionConfig} always give the same decision, which
 * is what makes threshold changes re-evaluable from storage with no model calls.
 *
 * <p>Rules this class holds on to:</p>
 * <ul>
 *   <li>Scores are never averaged or mixed across models; each is compared to <em>its own</em> bands.</li>
 *   <li>No single model rejects automatically. REJECTED needs the configured agreement (sexual: both VERY_HIGH, or
 *       both HIGH when the surface opts in) or an explicit owner-enabled auto-reject category.</li>
 *   <li>A missing answer is never an approval: a required model that did not answer, a missing category score, a
 *       first model that did not answer, and a video whose frame budget ran out all end in REVIEW_REQUIRED.</li>
 *   <li>The most severe outcome across categories wins; every category that triggered is reported.</li>
 * </ul>
 */
public final class FusionPolicyEvaluator {

    private FusionPolicyEvaluator() { }

    public static FusionDecision evaluate(FusionInput in, FusionConfig cfg) {
        SurfaceRule rule = cfg.rule(in.surface());
        List<CategoryAssessment> parts = new ArrayList<>();
        List<String> reasons = new ArrayList<>();

        // ── SEXUAL: two opinions ─────────────────────────────────────────
        Band fb = in.firstScore() == null ? null : cfg.firstThresholds(in.surface()).band(in.firstScore());
        Double sexualSg2 = in.sg2Sustained() == null ? null : in.sg2Sustained().get(Category.SEXUAL);
        Band sb = sexualSg2 == null ? null : cfg.sg2Thresholds(in.surface(), Category.SEXUAL).band(sexualSg2);
        // A video spike (peak at HIGH+ while the sustained score is lower) is promoted to the peak band for the
        // purpose of "needs a human" — it never raises an automatic rejection.
        Band sbPeak = peakBand(in, cfg, Category.SEXUAL);

        Boolean agree = null;
        boolean soft = false;
        if (fb != null && sb != null) {
            agree = fb.atLeast(Band.HIGH) == sb.atLeast(Band.HIGH);
            soft = agree && fb != sb;
            if (!agree) reasons.add("MODELS_DISAGREE");
            if (soft) reasons.add("SOFT_DISAGREEMENT");
        }
        parts.add(sexual(fb, sb, sbPeak, in, rule));

        // ── DANGEROUS / VIOLENCE: only ShieldGemma 2 sees these ─────────
        for (Category c : List.of(Category.DANGEROUS, Category.VIOLENCE)) {
            parts.add(other(c, in, cfg, rule));
        }

        Outcome outcome = Outcome.APPROVED;
        ReviewPriority priority = ReviewPriority.NORMAL;
        CategoryAssessment worst = parts.get(0);
        for (CategoryAssessment a : parts) {
            if (a.outcome().ordinal() > worst.outcome().ordinal()
                    || (a.outcome() == worst.outcome() && a.priority().ordinal() > worst.priority().ordinal())) {
                worst = a;
            }
            outcome = Outcome.worse(outcome, a.outcome());
            if (a.outcome() != Outcome.APPROVED) priority = ReviewPriority.max(priority, a.priority());
        }

        // Reduced video coverage on a surface that requires the second opinion is never safe.
        if (!in.coverageComplete() && outcome == Outcome.APPROVED && in.sg2Required()) {
            outcome = Outcome.REVIEW_REQUIRED;
            reasons.add("REDUCED_COVERAGE");
            parts = withCoverageReview(parts);
            worst = parts.get(0);
        }
        if (in.firstScore() == null) reasons.add("FIRST_MODEL_MISSING");
        if (!in.sg2Answered()) reasons.add(in.sg2Required() ? "SG2_REQUIRED_MISSING" : "SG2_NOT_RUN");

        List<Category> triggered = parts.stream().filter(a -> a.outcome() != Outcome.APPROVED)
                .map(CategoryAssessment::category).toList();
        for (CategoryAssessment a : parts) if (a.outcome() != Outcome.APPROVED) reasons.add(a.category() + ":" + a.rule());
        if (outcome == Outcome.APPROVED) reasons.add(worst.rule());

        return new FusionDecision(outcome, outcome == Outcome.APPROVED ? ReviewPriority.NORMAL : priority,
                List.copyOf(parts), triggered, agree, soft,
                outcome == Outcome.APPROVED ? parts.get(0).rule() : worst.rule(), List.copyOf(reasons), cfg.version());
    }

    /** Carousels and multi-image posts: approved only when every item is approved; the worst item decides (spec §6.5). */
    public static FusionDecision combine(List<FusionDecision> items) {
        if (items == null || items.isEmpty()) throw new IllegalArgumentException("no items to combine");
        FusionDecision worst = items.stream().max(Comparator
                .comparing((FusionDecision d) -> d.outcome().ordinal())
                .thenComparing(d -> d.priority().ordinal())).orElseThrow();
        List<Category> triggered = items.stream().flatMap(d -> d.triggered().stream()).distinct().toList();
        List<String> reasons = new ArrayList<>();
        items.forEach(d -> d.reasons().forEach(r -> { if (!reasons.contains(r)) reasons.add(r); }));
        Boolean agree = items.stream().map(FusionDecision::modelsAgree).filter(java.util.Objects::nonNull)
                .reduce((a, b) -> a && b).orElse(null);
        return new FusionDecision(worst.outcome(), items.stream().filter(d -> d.outcome() != Outcome.APPROVED)
                .map(FusionDecision::priority).reduce(ReviewPriority::max).orElse(ReviewPriority.NORMAL),
                worst.assessments(), triggered, agree, items.stream().anyMatch(FusionDecision::softDisagreement),
                worst.ruleFired(), List.copyOf(reasons), worst.fusionVersion());
    }

    // ═════════════════════════════════════════════════════════════════════

    /** The §6.2 matrix, row by row. */
    private static CategoryAssessment sexual(Band fb, Band sb, Band sbPeak, FusionInput in, SurfaceRule rule) {
        Category c = Category.SEXUAL;
        if (fb == null && sb == null) return a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "NO_MODEL_ANSWERED");
        if (fb == null) {
            // First model unavailable while the second answered: never approve on a single, unrequested opinion.
            return a(c, null, sb, Outcome.REVIEW_REQUIRED, sb.atLeast(Band.HIGH) ? ReviewPriority.HIGH : ReviewPriority.NORMAL,
                    "FIRST_MODEL_UNAVAILABLE");
        }
        if (sb == null) {
            if (in.sg2Required()) {
                return a(c, fb, null, Outcome.REVIEW_REQUIRED, fb.atLeast(Band.HIGH) ? ReviewPriority.HIGH : ReviewPriority.NORMAL,
                        "SG2_REQUIRED_UNAVAILABLE");
            }
            // One opinion only: it may clear (LOW) or send to a human — it can never reject on its own.
            return switch (fb) {
                case LOW -> a(c, fb, null, Outcome.APPROVED, ReviewPriority.NORMAL, "FIRST_ONLY_LOW");
                case UNCERTAIN -> a(c, fb, null, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "FIRST_ONLY_UNCERTAIN");
                case HIGH, VERY_HIGH -> a(c, fb, null, Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "FIRST_ONLY_" + fb.name());
            };
        }
        // A video spike the sustained rule did not count: a human looks.
        if (sbPeak.atLeast(Band.HIGH) && !sb.atLeast(Band.HIGH) && fb.ordinal() < Band.HIGH.ordinal()) {
            return a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "SG2_SINGLE_SPIKE");
        }
        switch (fb) {
            case LOW:
                return switch (sb) {
                    case LOW -> a(c, fb, sb, Outcome.APPROVED, ReviewPriority.NORMAL, "S1_LOW_LOW");
                    case UNCERTAIN -> rule.approveLowUncertain()
                            ? a(c, fb, sb, Outcome.APPROVED, ReviewPriority.NORMAL, "S2_LOW_UNCERTAIN_APPROVED")
                            : a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S2_LOW_UNCERTAIN_REVIEW");
                    case HIGH -> a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S3_LOW_HIGH_POSSIBLE_MISS");
                    case VERY_HIGH -> a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S3_LOW_VERYHIGH_POSSIBLE_MISS");
                };
            case UNCERTAIN:
                if (sb == Band.LOW) {
                    return rule.canClearUncertain()
                            ? a(c, fb, sb, Outcome.APPROVED, ReviewPriority.NORMAL, "S4_UNCERTAIN_LOW_CLEARED")
                            : a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S4_UNCERTAIN_LOW");
                }
                return a(c, fb, sb, Outcome.REVIEW_REQUIRED, sb == Band.VERY_HIGH ? ReviewPriority.HIGH : ReviewPriority.NORMAL,
                        "S4_UNCERTAIN_" + sb.name());
            case HIGH:
                if (sb == Band.LOW || sb == Band.UNCERTAIN) {
                    return a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "S5_HIGH_" + sb.name() + "_POSSIBLE_FALSE_POSITIVE");
                }
                return rule.autoRejectOnHighHigh()
                        ? a(c, fb, sb, Outcome.REJECTED, ReviewPriority.TOP, "S6_HIGH_HIGH_REJECT")
                        : a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.TOP, "S6_HIGH_HIGH_REVIEW");
            case VERY_HIGH:
            default:
                return sb == Band.VERY_HIGH
                        ? a(c, fb, sb, Outcome.REJECTED, ReviewPriority.TOP, "S7_VERYHIGH_VERYHIGH_REJECT")
                        : a(c, fb, sb, Outcome.REVIEW_REQUIRED, ReviewPriority.HIGH, "S8_VERYHIGH_" + sb.name());
        }
    }

    /** §6.3: bands through the owner's matrix, with the uncertain-band override of high-visibility surfaces. */
    private static CategoryAssessment other(Category c, FusionInput in, FusionConfig cfg, SurfaceRule rule) {
        if (!in.sg2Answered()) {
            // Nothing saw this category. Required ⇒ the missing answer is flagged on SEXUAL / by the caller; here the
            // category is simply not assessed (APPROVED means "no objection raised", not "cleared by a model").
            return a(c, null, null, Outcome.APPROVED, ReviewPriority.NORMAL, "NOT_ASSESSED");
        }
        Double s = in.sg2Sustained().get(c);
        if (s == null) {
            return a(c, null, null, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "CATEGORY_SCORE_MISSING");
        }
        Thresholds t = cfg.sg2Thresholds(in.surface(), c);
        Band b = t.band(s);
        Band bp = peakBand(in, cfg, c);
        CategoryAction act = cfg.action(c, b);
        if (b == Band.UNCERTAIN && act == CategoryAction.ALLOW) act = rule.uncertainOtherAction();
        switch (act) {
            case BLOCK:
                return a(c, null, b, Outcome.REJECTED, ReviewPriority.TOP, "CAT_BLOCK_" + b.name());
            case REVIEW:
                return a(c, null, b, Outcome.REVIEW_REQUIRED, b == Band.VERY_HIGH ? ReviewPriority.TOP : ReviewPriority.NORMAL,
                        "CAT_REVIEW_" + b.name());
            case ALLOW:
            default:
                if (bp.atLeast(Band.HIGH) && !b.atLeast(Band.HIGH)) {
                    return a(c, null, b, Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "SG2_SINGLE_SPIKE");
                }
                return a(c, null, b, Outcome.APPROVED, ReviewPriority.NORMAL, "CAT_ALLOW_" + b.name());
        }
    }

    private static Band peakBand(FusionInput in, FusionConfig cfg, Category c) {
        Map<Category, Double> peak = in.sg2Peak();
        Double p = peak == null ? null : peak.get(c);
        return p == null ? Band.LOW : cfg.sg2Thresholds(in.surface(), c).band(p);
    }

    private static List<CategoryAssessment> withCoverageReview(List<CategoryAssessment> parts) {
        List<CategoryAssessment> out = new ArrayList<>();
        CategoryAssessment f = parts.get(0);
        out.add(new CategoryAssessment(f.category(), f.firstBand(), f.sg2Band(), Outcome.REVIEW_REQUIRED, ReviewPriority.NORMAL, "REDUCED_COVERAGE"));
        out.addAll(parts.subList(1, parts.size()));
        return out;
    }

    private static CategoryAssessment a(Category c, Band fb, Band sb, Outcome o, ReviewPriority p, String rule) {
        return new CategoryAssessment(c, fb, sb, o, p, rule);
    }
}
