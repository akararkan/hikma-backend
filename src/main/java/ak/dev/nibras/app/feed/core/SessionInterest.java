package ak.dev.nibras.app.feed.core;

import java.util.HashMap;
import java.util.Map;

/**
 * The Reels session embedding (spec §14.7): an exponential moving average over the topics
 * of what the viewer just did. After every Reel the vector moves, so within roughly
 * 10–20 Reels the next batch visibly reflects behaviour — but one completed Reel moves it
 * by {@code alpha}, never to a one-topic feed (the sequencer caps topic runs on top of this).
 *
 * <p>Signals are signed: completion, replay, like, share, save and follow pull a topic up,
 * a fast skip pushes it down only gently (one skip is never a strong negative, test #21),
 * and an explicit hide / not-interested pushes it down hard.</p>
 */
public final class SessionInterest {

    private SessionInterest() { }

    public enum Signal {
        WATCH_PARTIAL(0.25), COMPLETE(1.0), REPLAY(1.2), LIKE(1.0), COMMENT(1.2), SHARE(1.5),
        SAVE(1.5), FOLLOW(2.0), FAST_SKIP(-0.20), HIDE(-2.0), NOT_INTERESTED(-2.5);

        public final double weight;
        Signal(double w) { weight = w; }
    }

    /** Returns the updated vector (a copy); the input is not modified. */
    public static Map<Integer, Double> update(Map<Integer, Double> vector, Integer topicId,
                                              Signal signal, double alpha, double scale) {
        Map<Integer, Double> next = new HashMap<>(vector == null ? Map.of() : vector);
        double decay = 1.0 - alpha / 3.0;                 // everything fades slowly…
        next.replaceAll((k, v) -> v * decay);
        if (topicId != null) {
            double w = signal.weight * Math.max(0.0, scale);
            next.merge(topicId, alpha * w, Double::sum);   // …the touched topic moves by alpha·signal
            double v = next.get(topicId);
            next.put(topicId, Math.max(-1.0, Math.min(3.0, v)));
        }
        next.values().removeIf(v -> Math.abs(v) < 0.005);
        return next;
    }

    /** Signed relevance 0..1 of a topic for the viewer's session. */
    public static double relevance(Map<Integer, Double> vector, Integer topicId) {
        if (vector == null || topicId == null) return 0;
        double v = vector.getOrDefault(topicId, 0.0);
        return v <= 0 ? 0 : 1.0 - Math.exp(-v * 1.5);
    }

    /** Share of the vector's positive mass held by the strongest topic (for diversity checks). */
    public static double dominance(Map<Integer, Double> vector) {
        if (vector == null || vector.isEmpty()) return 0;
        double sum = 0, max = 0;
        for (double v : vector.values()) { if (v > 0) { sum += v; max = Math.max(max, v); } }
        return sum <= 0 ? 0 : max / sum;
    }
}
