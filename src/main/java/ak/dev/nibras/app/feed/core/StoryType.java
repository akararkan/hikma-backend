package ak.dev.nibras.app.feed.core;

/** Story types of the For You / Friends feeds (spec §3.5), plus the Reels unit of §16. */
public enum StoryType {
    ORIGINAL, FRIEND_LIKED, FRIEND_REACTED, FRIEND_COMMENTED, FRIEND_REPLIED,
    FRIEND_SHARED, FRIEND_ANSWERED, FRIEND_REEL_ACTIVITY, RECOMMENDED, TRENDING, REELS_UNIT;

    /** A story whose headline is friend activity — it consumes a social slot. */
    public boolean isFriendActivity() {
        return switch (this) {
            case FRIEND_LIKED, FRIEND_REACTED, FRIEND_COMMENTED, FRIEND_REPLIED,
                 FRIEND_SHARED, FRIEND_ANSWERED, FRIEND_REEL_ACTIVITY -> true;
            default -> false;
        };
    }

    public static StoryType forPrimary(ActionType primary, boolean reel) {
        if (reel && (primary == ActionType.LIKE || primary == ActionType.REACTION
                || primary == ActionType.COMMENT || primary == ActionType.REPLY)) {
            return FRIEND_REEL_ACTIVITY;
        }
        return switch (primary) {
            case LIKE     -> FRIEND_LIKED;
            case REACTION -> FRIEND_REACTED;
            case COMMENT  -> FRIEND_COMMENTED;
            case REPLY    -> FRIEND_REPLIED;
            case SHARE    -> FRIEND_SHARED;
            case ANSWER   -> FRIEND_ANSWERED;
        };
    }
}
