package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

/**
 * How the viewer is connected to an actor (spec §3.1). The tier decides whether
 * the actor may create social context at all, and how much weight their action
 * carries. {@link #NONE} never creates social context.
 */
public enum RelationshipTier {
    CLOSE_FRIEND, MUTUAL, FOLLOWING, FOLLOWER, NONE;

    public double weight(FeedProperties.Social p) {
        return switch (this) {
            case CLOSE_FRIEND -> p.getTierCloseFriend();
            case MUTUAL       -> p.getTierMutual();
            case FOLLOWING    -> p.getTierFollowing();
            case FOLLOWER     -> p.getTierFollower();
            case NONE         -> 0.0;
        };
    }

    /** Eligible as a social-context actor under the current configuration. */
    public boolean eligible(FeedProperties.Social p) {
        return switch (this) {
            case NONE -> false;
            case FOLLOWER -> p.isIncludeFollowers();
            default -> true;
        };
    }

    /** The viewer follows this actor (directly), so the actor's own posts reach the viewer. */
    public boolean viewerFollows() {
        return this == MUTUAL || this == FOLLOWING || this == CLOSE_FRIEND;
    }

    public static RelationshipTier of(boolean viewerFollowsActor, boolean actorFollowsViewer, boolean closeFriend) {
        if (closeFriend && (viewerFollowsActor || actorFollowsViewer)) return CLOSE_FRIEND;
        if (viewerFollowsActor && actorFollowsViewer) return MUTUAL;
        if (viewerFollowsActor) return FOLLOWING;
        if (actorFollowsViewer) return FOLLOWER;
        return NONE;
    }
}
