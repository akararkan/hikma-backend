package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.core.SocialModels.ActivitySettings;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;

/**
 * May this actor's action be shown to THIS viewer as social context? (spec §3.4, rule 2a.)
 *
 * <ul>
 *   <li>{@code NOBODY}  — never, for any viewer (acceptance test #6);</li>
 *   <li>{@code EVERYONE} — anyone with a relationship to the actor;</li>
 *   <li>{@code FOLLOWERS} — only people who follow the actor (the viewer follows the actor);</li>
 *   <li>{@code MUTUALS} — only when the follow goes both ways;</li>
 *   <li>per-action toggles: likes/reactions, comments/replies/answers and shares can be hidden
 *       independently — a comment is public on the post anyway, a like can stay private.</li>
 * </ul>
 */
public final class ActivityVisibility {

    private ActivityVisibility() { }

    public static boolean allows(ActivitySettings s, Actor actor, ActionType action) {
        if (s == null) s = ActivitySettings.DEFAULT;
        if (actor == null || actor.tier() == RelationshipTier.NONE) return false;
        boolean audienceOk = switch (s.shareWith()) {
            case NOBODY -> false;
            case EVERYONE -> true;
            case FOLLOWERS -> actor.viewerFollows();
            case MUTUALS -> actor.viewerFollows() && actor.actorFollows();
        };
        if (!audienceOk) return false;
        return switch (action) {
            case LIKE, REACTION -> s.shareLikes();
            case COMMENT, REPLY, ANSWER -> s.shareComments();
            case SHARE -> s.shareShares();
        };
    }
}
