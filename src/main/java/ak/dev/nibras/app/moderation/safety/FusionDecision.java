package ak.dev.nibras.app.moderation.safety;

import java.util.List;
import java.util.Map;

/**
 * The explainable, storable result of {@link FusionPolicyEvaluator} (spec §6 preamble): every category's
 * bands from both models, the rule that fired, whether the models agreed, and human-readable reason codes.
 */
public record FusionDecision(Outcome outcome,
                             ReviewPriority priority,
                             List<CategoryAssessment> assessments,
                             List<Category> triggered,
                             Boolean modelsAgree,
                             boolean softDisagreement,
                             String ruleFired,
                             List<String> reasons,
                             int fusionVersion) {

    public record CategoryAssessment(Category category, Band firstBand, Band sg2Band, Outcome outcome,
                                     ReviewPriority priority, String rule) {}

    /** The item may be shown. */
    public boolean approved() { return outcome == Outcome.APPROVED; }

    /** Plain map for the JSONB column / admin API. */
    public Map<String, Object> toMap() {
        return Map.of(
                "outcome", outcome.name(),
                "priority", priority.name(),
                "modelsAgree", modelsAgree == null ? "n/a" : modelsAgree,
                "softDisagreement", softDisagreement,
                "ruleFired", ruleFired,
                "reasons", reasons,
                "triggered", triggered.stream().map(Enum::name).toList(),
                "fusionVersion", fusionVersion,
                "assessments", assessments.stream().map(a -> Map.of(
                        "category", a.category().name(),
                        "firstBand", a.firstBand() == null ? "n/a" : a.firstBand().name(),
                        "sg2Band", a.sg2Band() == null ? "n/a" : a.sg2Band().name(),
                        "outcome", a.outcome().name(),
                        "priority", a.priority().name(),
                        "rule", a.rule())).toList());
    }
}
