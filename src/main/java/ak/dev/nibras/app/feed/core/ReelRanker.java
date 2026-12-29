package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelModels.ReelCandidate;
import ak.dev.nibras.app.feed.core.ReelModels.ReelStats;

/**
 * ReelValue (spec §14.5). Probabilities are Bayesian-smoothed rates of the Reel's own
 * performance against a duration-bucket baseline (§14.4: always compare within the same
 * length bucket, or short Reels win on length alone), personalised by topic relevance.
 * Watch time alone is never the objective: completion, replay, share, save, follow and the
 * negative signals are all in the sum.
 */
public final class ReelRanker {

    private ReelRanker() { }

    /** Cohort / bucket baseline the Reel is compared against (see {@link TestPoolPolicy}). */
    public record Baseline(double completion, double watchRatio, double share, double save, double follow) {
        public static Baseline defaults(FeedProperties.Reels r) {
            return new Baseline(r.getBaselineCompletion(), 0.55, r.getBaselineShare(),
                    r.getBaselineSave(), r.getBaselineFollow());
        }
    }

    public static double value(ReelCandidate c, Baseline base, FeedProperties props, java.time.Instant now) {
        FeedProperties.Reels r = props.getReels();
        double alpha = props.getRanking().getAlpha();
        ReelStats s = c.stats();
        double imp = s.qualifiedImpressions();
        double views = s.qualifiedViews();

        // E[watch ratio], normalised by the duration-bucket baseline and mapped to 0..1
        double wr = FeedMath.smoothedRate(s.watchRatioSum(), views, base.watchRatio(), alpha);
        double watchNorm = FeedMath.clamp01(wr / Math.max(0.05, base.watchRatio()) / 2.0);

        double personal = 0.7 + 0.6 * c.topicRel();   // topic-relevant viewers complete more
        double pComplete = Math.min(1, FeedMath.smoothedRate(s.completions(), views, base.completion(), alpha) * personal);
        double pReplay   = FeedMath.smoothedRate(s.replays(), views, 0.05, alpha);
        double pLike     = FeedMath.smoothedRate(s.likes(), imp, 0.05, alpha);
        double pComment  = FeedMath.smoothedRate(s.comments(), imp, 0.008, alpha);
        double pShare    = FeedMath.smoothedRate(s.shares(), imp, base.share(), alpha);
        double pSave     = FeedMath.smoothedRate(s.saves(), imp, base.save(), alpha);
        double pFollow   = FeedMath.smoothedRate(s.follows(), imp, base.follow(), alpha)
                           * (c.viewerFollowsCreator() ? 0.0 : 1.0);   // already following → no follow lift
        double pFastSkip = Math.min(1, FeedMath.smoothedRate(s.fastSkips(), imp, 0.25, alpha) * (1.2 - 0.5 * c.topicRel()));
        double pHide     = FeedMath.smoothedRate(s.hides(), imp, 0.004, alpha);
        double pReport   = FeedMath.smoothedRate(s.reports(), imp, 0.0005, alpha);

        double ageH = FeedMath.ageHours(c.createdAt(), now);
        double hl = (pComplete > base.completion() * 1.1 && imp >= 50) ? r.getHalfLifeBoostedHours() : r.getHalfLifeHours();
        double fresh = FeedMath.freshness(ageH, hl);

        double creator = Math.max(0, c.creatorAffinity()) * 0.4;   // gentle: Reels discovery is interest-first

        return r.getWWatchRatio() * watchNorm
                + r.getWComplete() * pComplete
                + r.getWReplay() * pReplay
                + r.getWLike() * pLike
                + r.getWComment() * pComment
                + r.getWShare() * pShare
                + r.getWSave() * pSave
                + r.getWFollow() * pFollow
                + r.getWSocial() * c.socialBoost()
                + r.getWTopic() * c.topicRel()
                + r.getWFresh() * fresh
                + creator
                + r.getWFastSkip() * pFastSkip
                + r.getWHide() * pHide
                + r.getWReport() * pReport
                + r.getWQuality() * c.qualityRisk();
    }
}
