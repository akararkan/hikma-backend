package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SessionInterest.Signal;

/**
 * Server-side derivation of the Reels signal definitions (spec §14.4) from raw observations.
 * Clients report what happened ({@code watchMs}, {@code durationMs}); they never report what it
 * <i>means</i>. Pure, so the definitions are unit-tested against the document.
 */
public final class ReelEventRules {

    private ReelEventRules() { }

    /** What one view ({@code reel_view_end}) amounts to. */
    public record Derived(boolean qualifiedStart, boolean qualifiedView, boolean fastSkip, boolean completed,
                          int loops, double watchRatio) {
        /** True when this view says anything about the viewer's interests (autoplay without attention does not). */
        public boolean informative() { return qualifiedStart; }
    }

    /**
     * @param scrollingBurst the viewer is flicking through Reels (several skips within seconds): such a skip
     *                       is rapid scrolling, not a verdict on the Reel (§14.4 "excluding rapid scrolling bursts")
     */
    public static Derived derive(int watchMs, int durationMs, int clientLoops, boolean scrollingBurst,
                                 FeedProperties.Reels cfg) {
        int watch = Math.max(0, watchMs);
        int dur = Math.max(0, durationMs);
        boolean qualifiedStart = watch >= cfg.getQualifiedStartMs();
        boolean qualifiedView = watch >= cfg.getQualifiedViewMs()
                || (dur > 0 && dur <= cfg.getShortReelMs() && watch >= dur / 2);
        boolean fastSkip = watch < cfg.getFastSkipMs() && !scrollingBurst;
        boolean completed = dur > 0 && watch >= cfg.getCompletionRatio() * dur;
        // loops are the plays AFTER the first full one: watching 1.0× the duration is a completion,
        // 2.0× is one loop. The client's own loop count may only raise this, never lower it.
        int loops = Math.max(0, clientLoops);
        if (dur > 0) loops = Math.max(loops, (int) Math.floor((double) watch / dur - 0.05));
        // watch ratio is capped at 1 per loop (§14.4)
        double ratio = dur <= 0 ? 0 : Math.min(1.0, (double) watch / dur);
        return new Derived(qualifiedStart, qualifiedView, fastSkip, completed, loops, ratio);
    }

    /** The session-interest signal a finished view produces, or {@code null} when it teaches nothing. */
    public static Signal signalOf(Derived d) {
        if (!d.informative() && !d.fastSkip()) return null;            // autoplay without attention: no learning
        if (d.fastSkip()) return Signal.FAST_SKIP;                      // gentle (one skip is never a strong negative)
        if (d.loops() > 0) return Signal.REPLAY;
        if (d.completed()) return Signal.COMPLETE;
        return d.qualifiedView() ? Signal.WATCH_PARTIAL : null;
    }

    /** Maps a {@code reel_interaction.interaction} value to a signal; caption / sound toggles teach nothing. */
    public static Signal interactionSignal(String interaction) {
        if (interaction == null) return null;
        return switch (interaction.trim().toLowerCase()) {
            case "like" -> Signal.LIKE;
            case "comment" -> Signal.COMMENT;
            case "share" -> Signal.SHARE;
            case "save" -> Signal.SAVE;
            case "follow" -> Signal.FOLLOW;
            default -> null;
        };
    }

    public static Signal feedbackSignal(String feedback) {
        if (feedback == null) return null;
        return switch (feedback.trim().toLowerCase()) {
            case "hide" -> Signal.HIDE;
            case "not_interested", "show_fewer" -> Signal.NOT_INTERESTED;
            default -> null;
        };
    }

    /** Strong signals invalidate the cached next batch (§14.7 "rapid adaptation"). */
    public static boolean strong(Signal s) {
        return s != null && s != Signal.FAST_SKIP && s != Signal.WATCH_PARTIAL;
    }
}
