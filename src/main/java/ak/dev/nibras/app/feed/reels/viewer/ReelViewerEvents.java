package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.ReelDtos.ReelEvent;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ViewerEvent;

import java.util.Locale;
import java.util.Set;

/**
 * Maps the viewer's spec §9.3 event names onto the Reels engine's event model. Learning events become engine events
 * (views, loops, interactions, feedback); pure UI events (pause, mute, scrub, speed, quality, opening sheets) are
 * only counted as anonymous metrics — they teach the ranking nothing and carry no personal data. Pure.
 */
public final class ReelViewerEvents {

    private ReelViewerEvents() { }

    /** Every name the viewer may send. */
    public static final Set<String> TYPES = Set.of("impression", "view_start", "view_3s", "view_50_percent", "completion",
            "replay", "pause", "mute_toggle", "like", "unlike", "comment_open", "comment_post", "share_open",
            "share_target", "save", "unsave", "follow", "profile_open", "sound_open", "tag_open", "not_interested",
            "report_open", "report_submit", "scrub", "speed_change", "quality_change", "error", "view_end");

    /** UI-only events: metrics, never engine signals. */
    public static final Set<String> UI_ONLY = Set.of("pause", "mute_toggle", "unlike", "unsave", "comment_open",
            "share_open", "profile_open", "sound_open", "tag_open", "report_open", "scrub", "speed_change", "quality_change");

    public static String norm(String type) {
        return type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
    }

    /** The engine event for a learning event, or {@code null} for a UI-only / unknown one. */
    public static ReelEvent toEngine(ViewerEvent e) {
        if (e == null || e.reelId() == null) return null;
        String t = norm(e.type());
        if (!TYPES.contains(t) || UI_ONLY.contains(t)) return null;
        String id = e.eventId();
        return switch (t) {
            case "impression" -> ev(e, "reel_impression", null, null, null, null);
            case "view_start" -> ev(e, "reel_view_start", null, null, null, null);
            case "view_3s" -> withMark(e, 3);
            case "view_50_percent" -> withMark(e, 50);
            case "completion" -> withMark(e, 100);
            case "view_end" -> ev(e, "reel_view_end", null, null, null, null);
            case "replay" -> ev(e, "reel_loop", null, null, null, null);
            case "like" -> ev(e, "reel_interaction", "like", null, null, null);
            case "comment_post" -> ev(e, "reel_interaction", "comment", null, null, null);
            case "share_target" -> ev(e, "reel_interaction", "share", null, null, null);
            case "save" -> ev(e, "reel_interaction", "save", null, null, null);
            case "follow" -> ev(e, "reel_interaction", "follow", null, null, null);
            case "not_interested" -> ev(e, "reel_feedback", null, "not_interested", null, null);
            case "report_submit" -> ev(e, "reel_feedback", null, "report", null, null);
            case "error" -> ev(e, "reel_stall", null, null, e.value(), null);
            default -> id == null ? null : null;
        };
    }

    private static ReelEvent withMark(ViewerEvent e, int mark) {
        return new ReelEvent(e.eventId(), "reel_view_progress", e.reelId(), e.sessionId(), null, e.at(), e.position(),
                null, null, null, null, mark, e.loopCount(), e.watchMs(), e.durationMs(), null, null, null, null, null);
    }

    private static ReelEvent ev(ViewerEvent e, String type, String interaction, String feedback, String reason, Integer stall) {
        return new ReelEvent(e.eventId(), type, e.reelId(), e.sessionId(), null, e.at(), e.position(), null, null, null,
                null, null, e.loopCount(), e.watchMs(), e.durationMs(), null, stall, interaction, feedback, reason);
    }
}
