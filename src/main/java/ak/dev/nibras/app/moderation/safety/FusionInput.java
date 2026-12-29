package ak.dev.nibras.app.moderation.safety;

import java.util.Map;

/**
 * Everything the pure evaluator knows about one media item (or one carousel item).
 *
 * @param surface        {@code MediaSurface.configKey()}
 * @param firstScore     the first model's SEXUAL score, null if it did not answer
 * @param sg2Sustained   ShieldGemma 2 score per category. For an image the score itself; for a video the K-th highest
 *                       frame score (a score reached by at least K frames — "sustained", spec §7.5). Null = not run / unavailable
 * @param sg2Peak        highest single score per category (equals sustained for images). A peak at HIGH+ with a lower
 *                       sustained band is a single spike and goes to review
 * @param sg2Required    ShieldGemma 2 must have answered for this item to be approved
 * @param coverageComplete false when a video's frame budget was exhausted before every planned frame was scored
 */
public record FusionInput(String surface, Double firstScore, Map<Category, Double> sg2Sustained,
                          Map<Category, Double> sg2Peak, boolean sg2Required, boolean coverageComplete) {

    public FusionInput {
        sg2Sustained = sg2Sustained == null ? null : Map.copyOf(sg2Sustained);
        sg2Peak = sg2Peak == null ? sg2Sustained : Map.copyOf(sg2Peak);
    }

    /** Still image: peak == sustained, full coverage. */
    public static FusionInput image(String surface, Double first, Map<Category, Double> sg2, boolean required) {
        return new FusionInput(surface, first, sg2, sg2, required, true);
    }

    public boolean sg2Answered() { return sg2Sustained != null && !sg2Sustained.isEmpty(); }
}
