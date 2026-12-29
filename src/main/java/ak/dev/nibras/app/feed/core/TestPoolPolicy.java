package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

/**
 * The staged ramp for new Reels (spec §14.6). Every eligible new Reel gets a guaranteed
 * minimum test audience and expands only if it performs — judged against its OWN cohort
 * (same duration bucket, language and topic), never against global averages, so a niche
 * Reel is not demoted for having a small audience.
 *
 * <pre>
 * 0 SAFETY  automated moderation / copyright / duplicate checks, before any distribution
 * 1 SEED    ≈100 qualified viewers, mostly topic+language matches, ≈20% random exploration
 * 2 EXPAND  ≈1,000
 * 3 SCALE   ≈10,000, additional integrity check
 * 4 BROAD   50,000+, eligible for Trending
 * </pre>
 */
public final class TestPoolPolicy {

    private TestPoolPolicy() { }

    public static final int SAFETY = 0, SEED = 1, EXPAND = 2, SCALE = 3, BROAD = 4;

    public enum Verdict { STAY, ADVANCE, HOLD }

    public record Decision(Verdict verdict, int nextStage, String reason,
                           double completionLcb, double shareRate, double hideRate) { }

    /** Rolling counters of one Reel in its current stage. */
    public record Counters(int stage, long impressions, long qualifiedViews, long completions,
                           long shares, long saves, long follows, long hides, long reports) { }

    /** Qualified audience a stage is allowed to reach before the next gate is evaluated. */
    public static long audience(int stage, FeedProperties.Reels r) {
        return switch (stage) {
            case SEED -> r.getStage1Audience();
            case EXPAND -> r.getStage2Audience();
            case SCALE -> r.getStage3Audience();
            case BROAD -> r.getStage4Audience();
            default -> 0;
        };
    }

    /**
     * Cohort baseline with shrinkage: until the cohort has enough samples it leans on the
     * global default, so a brand-new cohort cannot produce a baseline of 0 or 1.
     */
    public static ReelRanker.Baseline cohortBaseline(long cohortViews, long cohortCompletions, long cohortImpressions,
                                                    long cohortShares, long cohortSaves, long cohortFollows,
                                                    double cohortWatchRatioSum, FeedProperties.Reels r) {
        double k = r.getCohortMinSamples();
        double completion = FeedMath.smoothedRate(cohortCompletions, cohortViews, r.getBaselineCompletion(), k);
        double watch = FeedMath.smoothedRate(cohortWatchRatioSum, cohortViews, 0.55, k);
        double share = FeedMath.smoothedRate(cohortShares, cohortImpressions, r.getBaselineShare(), k);
        double save = FeedMath.smoothedRate(cohortSaves, cohortImpressions, r.getBaselineSave(), k);
        double follow = FeedMath.smoothedRate(cohortFollows, cohortImpressions, r.getBaselineFollow(), k);
        return new ReelRanker.Baseline(completion, watch, share, save, follow);
    }

    public static Decision decide(Counters c, ReelRanker.Baseline base, FeedProperties props) {
        FeedProperties.Reels r = props.getReels();
        double z = props.getRanking().getZ();

        double hideRate = c.impressions() <= 0 ? 0 : (double) c.hides() / c.impressions();
        double reportRate = c.impressions() <= 0 ? 0 : (double) c.reports() / c.impressions();
        double shareRate = c.impressions() <= 0 ? 0 : (double) c.shares() / c.impressions();
        double compLcb = FeedMath.wilsonLower(c.completions(), c.qualifiedViews(), z);

        // Rising report or hide rate → hold and send to moderation before any further stage.
        if (c.impressions() >= r.getHoldMinImpressions()
                && (reportRate >= r.getHoldReportRate() || hideRate >= r.getHoldHideRate())) {
            return new Decision(Verdict.HOLD, c.stage(), reportRate >= r.getHoldReportRate()
                    ? "REPORT_RATE" : "HIDE_RATE", compLcb, shareRate, hideRate);
        }

        if (c.stage() >= BROAD) return new Decision(Verdict.STAY, BROAD, "AT_TOP_STAGE", compLcb, shareRate, hideRate);
        if (c.stage() < SEED) return new Decision(Verdict.STAY, c.stage(), "AWAITING_SAFETY", compLcb, shareRate, hideRate);

        long needed = audience(c.stage(), r);
        if (c.impressions() < needed) {
            return new Decision(Verdict.STAY, c.stage(), "COLLECTING", compLcb, shareRate, hideRate);
        }

        // The gate: the LOWER confidence bound of a quality metric must beat the cohort baseline.
        boolean completionPasses = compLcb > base.completion();
        boolean sharePasses = FeedMath.wilsonLower(c.shares(), c.impressions(), z) > base.share();
        boolean savePasses = FeedMath.wilsonLower(c.saves(), c.impressions(), z) > base.save();
        boolean followPasses = FeedMath.wilsonLower(c.follows(), c.impressions(), z) > base.follow();
        if (completionPasses || sharePasses || savePasses || followPasses) {
            return new Decision(Verdict.ADVANCE, c.stage() + 1,
                    completionPasses ? "COMPLETION_LCB" : sharePasses ? "SHARE_LCB" : savePasses ? "SAVE_LCB" : "FOLLOW_LCB",
                    compLcb, shareRate, hideRate);
        }
        // Not good enough: stay at this stage (circulation continues on merit, but no expansion).
        return new Decision(Verdict.STAY, c.stage(), "BELOW_COHORT_BASELINE", compLcb, shareRate, hideRate);
    }

    /**
     * Is this Reel, at this stage, allowed to be shown to this viewer? Stage 1 is a seed
     * audience: mostly viewers with matching topic and language, a small share of
     * followers, and {@code seedRandomShare} (≈20%) random exploration. Later stages widen.
     *
     * @param roll a uniform random number in [0,1) — passed in so the decision is testable
     */
    public static boolean admits(int stage, boolean topicMatch, boolean languageMatch, boolean follower,
                                 long impressionsSoFar, double roll, FeedProperties.Reels r) {
        if (stage <= SAFETY) return false;
        if (stage >= BROAD) return true;
        // a stage never serves beyond its audience until it is promoted (no overshoot)
        if (impressionsSoFar >= audience(stage, r) * 1.2) return false;
        if (follower) return true;
        if (stage == SEED) {
            if (topicMatch && languageMatch) return true;
            return roll < r.getSeedRandomShare();
        }
        if (stage == EXPAND) return (topicMatch || languageMatch) || roll < 0.30;
        return topicMatch || roll < 0.60;   // SCALE
    }
}
