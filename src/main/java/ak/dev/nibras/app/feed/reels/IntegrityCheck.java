package ak.dev.nibras.app.feed.reels;

import java.time.Duration;
import java.time.Instant;

/**
 * Anti-manipulation hook for the test-pool ramp (spec §10 "artificial or coordinated engagement", §14.6 stage 3
 * "additional integrity check before large distribution"). Deliberately simple and explainable — it discards
 * <i>obviously</i> unreliable engagement rather than trying to be a fraud model:
 *
 * <ul>
 *   <li>events from accounts younger than {@value #MIN_ACCOUNT_AGE_HOURS} h do not count toward promotion
 *       once a Reel is in the SCALE stage or beyond;</li>
 *   <li>an account sending more than {@value #MAX_EVENTS_PER_MINUTE} events a minute is not a person watching;
 *       its events are stored but never counted;</li>
 *   <li>before a Reel enters BROAD, if most of its qualified views come from very young accounts, or one account
 *       supplied an implausible share of them, it is held for review instead of promoted.</li>
 * </ul>
 */
public final class IntegrityCheck {

    private IntegrityCheck() { }

    public static final int MIN_ACCOUNT_AGE_HOURS = 24;
    public static final int MAX_EVENTS_PER_MINUTE = 120;
    /** Share of qualified views from <24h accounts that triggers a hold (needs at least {@value #MIN_VIEWS_FOR_SHARE_CHECK} views). */
    public static final double YOUNG_ACCOUNT_SHARE_LIMIT = 0.5;
    public static final int MIN_VIEWS_FOR_SHARE_CHECK = 50;
    /** One account supplying more than this share of a Reel's qualified views is coordination, not an audience. */
    public static final double SINGLE_ACCOUNT_SHARE_LIMIT = 0.25;

    /** Is this account's engagement trustworthy enough to count toward a decision? */
    public static boolean trusted(Instant accountCreatedAt, long eventsLastMinute, Instant now) {
        if (eventsLastMinute > MAX_EVENTS_PER_MINUTE) return false;
        return accountCreatedAt == null
                || !accountCreatedAt.isAfter(now.minus(Duration.ofHours(MIN_ACCOUNT_AGE_HOURS)));
    }

    /** Whether engagement of an untrusted account is discarded for a Reel at this stage. */
    public static boolean discard(boolean trusted, boolean rateAbuse, int stage) {
        if (rateAbuse) return true;
        return !trusted && stage >= ak.dev.nibras.app.feed.core.TestPoolPolicy.SCALE;
    }

    /** @return a hold reason, or {@code null} when the Reel's audience looks organic */
    public static String coordinated(double qualifiedViews, double viewsFromYoungAccounts, long maxViewsByOneAccount) {
        if (qualifiedViews < MIN_VIEWS_FOR_SHARE_CHECK) return null;
        if (viewsFromYoungAccounts / qualifiedViews > YOUNG_ACCOUNT_SHARE_LIMIT) return "INTEGRITY_YOUNG_ACCOUNTS";
        if (maxViewsByOneAccount / qualifiedViews > SINGLE_ACCOUNT_SHARE_LIMIT) return "INTEGRITY_SINGLE_ACCOUNT";
        return null;
    }
}
