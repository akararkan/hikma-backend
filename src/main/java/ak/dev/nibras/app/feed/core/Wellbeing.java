package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

/**
 * Wellbeing guardrails (spec §14.10): Nibras measures success by satisfaction and
 * learning, not by maximum time spent. Pure decision logic; the service supplies the
 * viewer's continuous-watch minutes and local hour.
 */
public final class Wellbeing {

    private Wellbeing() { }

    public record Advice(boolean takeBreak, boolean lateNight, boolean suppressAutoplay, int breakAfterMinutes) { }

    public static Advice evaluate(int continuousMinutes, int localHour, boolean minor, FeedProperties.Reels r) {
        int limit = minor ? r.getMinorBreakNudgeMinutes() : r.getBreakNudgeMinutes();
        boolean late = r.getLateNightStartHour() > r.getLateNightEndHour()
                ? (localHour >= r.getLateNightStartHour() || localHour < r.getLateNightEndHour())
                : (localHour >= r.getLateNightStartHour() && localHour < r.getLateNightEndHour());
        return new Advice(continuousMinutes >= limit, late, minor && late, limit);
    }
}
