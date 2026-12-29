package ak.dev.nibras.app.moderation.safety;

import java.util.Map;

/**
 * One model's answer for one image (spec §4.1). {@code policyHash} is null for models without policy text.
 * Scores are that model's own numbers — not probabilities to be compared with another model's.
 */
public record ClassifierResult(String modelName, String modelVersion, String policyHash,
                               Map<Category, Double> scores, long durationMs, Map<String, Object> rawMetadata) {

    public ClassifierResult {
        scores = Map.copyOf(scores);
        rawMetadata = rawMetadata == null ? Map.of() : Map.copyOf(rawMetadata);
    }
}
