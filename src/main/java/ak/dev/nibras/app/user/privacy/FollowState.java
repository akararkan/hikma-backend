package ak.dev.nibras.app.user.privacy;

/** One viewer → one person (docs/privacy/PRIVATE_ACCOUNTS.md §1.1). */
public enum FollowState {
    NONE, FOLLOWING, REQUESTED, FOLLOWS_YOU, MUTUAL, SELF;

    /** Pure: the state from the four relationship facts. REQUESTED wins over FOLLOWS_YOU. */
    public static FollowState of(boolean self, boolean iFollow, boolean theyFollow, boolean requested) {
        if (self) return SELF;
        if (iFollow && theyFollow) return MUTUAL;
        if (iFollow) return FOLLOWING;
        if (requested) return REQUESTED;
        if (theyFollow) return FOLLOWS_YOU;
        return NONE;
    }
}
