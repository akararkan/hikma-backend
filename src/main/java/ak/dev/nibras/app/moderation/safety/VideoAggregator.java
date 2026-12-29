package ak.dev.nibras.app.moderation.safety;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Turns per-frame ShieldGemma 2 scores into the two numbers fusion needs per category (spec §7.5):
 * <b>sustained</b> = the K-th highest frame score (a level reached by at least K evaluated frames) and
 * <b>peak</b> = the highest single frame. A lone spike has a high peak and a low sustained score → review.
 */
public final class VideoAggregator {

    public record FrameScores(long tMs, Map<Category, Double> scores) {}

    public record Aggregate(Map<Category, Double> sustained, Map<Category, Double> peak) {}

    private VideoAggregator() { }

    public static Aggregate aggregate(List<FrameScores> frames, int k) {
        Map<Category, Double> sustained = new EnumMap<>(Category.class);
        Map<Category, Double> peak = new EnumMap<>(Category.class);
        if (frames == null || frames.isEmpty()) return new Aggregate(sustained, peak);
        for (Category c : Category.values()) {
            List<Double> v = new ArrayList<>();
            for (FrameScores f : frames) {
                Double s = f.scores().get(c);
                if (s != null) v.add(s);
            }
            if (v.isEmpty()) continue;
            v.sort(Collections.reverseOrder());
            peak.put(c, v.get(0));
            sustained.put(c, v.get(Math.min(Math.max(1, k), v.size()) - 1));
        }
        return new Aggregate(sustained, peak);
    }
}
