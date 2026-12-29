package ak.dev.nibras.app.user.dto.response;

/**
 * The viewer → target relationship. The last four components are additive (docs/privacy/PRIVATE_ACCOUNTS.md §4):
 * {@code followState} is one of NONE / FOLLOWING / REQUESTED / FOLLOWS_YOU / MUTUAL / SELF, and
 * {@code canViewContent} tells a client whether to show the full profile or the locked "private account" view.
 */
public record SocialStatusResponse(
        boolean isFollowing,
        boolean isBlocking,
        boolean isRestricting,
        boolean isBlockedByThem,
        long    followerCount,
        long    followingCount,
        boolean isRequested,
        String  followState,
        boolean accountPrivate,
        boolean canViewContent
) {
    /** The pre-private-accounts shape, kept so existing callers compile unchanged. */
    public SocialStatusResponse(boolean isFollowing, boolean isBlocking, boolean isRestricting, boolean isBlockedByThem,
                                long followerCount, long followingCount) {
        this(isFollowing, isBlocking, isRestricting, isBlockedByThem, followerCount, followingCount,
                false, isFollowing ? "FOLLOWING" : "NONE", false, !isBlockedByThem && !isBlocking);
    }
}
