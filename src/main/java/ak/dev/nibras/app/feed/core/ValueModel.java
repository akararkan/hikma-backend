package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;

/**
 * The personalised value score (spec §12). Two interchangeable models share one feature
 * record, so the transparent rule formula can run today and a learned model can replace
 * {@link #value} later without touching the pipeline:
 *
 * <ul>
 *   <li>{@code VALUE} — the multi-task formula of §12.1 with the §12.2 weights. The
 *       probabilities are Bayesian-smoothed per-impression rates (§10), not learned,
 *       which is exactly the "rules before ML" position of Phase 4;</li>
 *   <li>{@code RULES} — the transparent formula of §12.4.</li>
 * </ul>
 *
 * Hard rules (privacy, blocks, moderation) are NOT in this score — they are an
 * eligibility gate that runs before ranking (§6, rule 1).
 */
public final class ValueModel {

    private ValueModel() { }

    /** Everything the scorer needs about one (viewer, post) pair. */
    public record Features(
            Format format,
            ContentClass contentClass,
            double ageHours,
            /** Qualified impressions (falls back to views when impressions are not yet recorded). */
            double impressions,
            long likes, long comments, long shares, long saves,
            /** Video/Reel completions per qualified start; ignored for non-video. */
            double completionRate,
            double topicRel,            // 0..1  R(topic)
            double relationshipRel,     // -1..1 R(relationship to author)
            double socialBoost,         // 0..1
            double qualityRisk,         // 0..1  Q
            double explicitNegative,    // 0..1  hide / not-interested / "show fewer" pressure on this post/author/topic
            boolean seen,
            boolean untested) { }

    /** Post format as ranking sees it (§13). */
    public enum Format { TEXT, IMAGE, REEL, VIDEO, RESEARCH, QA }

    /** Result with the pieces needed for explanations and for demotion of social stories. */
    public record Scored(double score, double scoreWithoutSocial, double pLike, double pComment,
                         double pShare, double pSave, double pHide, double pSkip, double freshness) { }

    /** Initial design priorities of §13 as multipliers: Low .6 · Medium 1 · High 1.4 · Very high 1.8 · n/a 0. */
    record FormatProfile(double like, double comment, double share, double save, double watch,
                         double reading, double topic, double author, double social) {
        static final double L = .6, M = 1.0, H = 1.4, V = 1.8;

        static FormatProfile of(Format f) {
            return switch (f) {
                case TEXT     -> new FormatProfile(M, H, H, H, 0, H, V, H, H);
                case IMAGE    -> new FormatProfile(M, M, H, H, 0, 0, H, H, H);
                case REEL     -> new FormatProfile(M, M, H, H, V, 0, V, H, V);
                case VIDEO    -> new FormatProfile(M, M, H, H, V, 0, H, H, H);
                case RESEARCH -> new FormatProfile(M, H, H, V, 0, V, V, H, M);
                case QA       -> new FormatProfile(M, H, M, H, 0, M, V, H, H);
            };
        }
    }

    public static Scored score(Features f, FeedProperties props) {
        return "RULES".equalsIgnoreCase(props.getRanking().getModel())
                ? rules(f, props.getRanking()) : value(f, props.getRanking());
    }

    // ── §12.1 / §12.2 ────────────────────────────────────────────────────────

    static Scored value(Features f, FeedProperties.Ranking r) {
        FormatProfile fp = FormatProfile.of(f.format());
        double imp = f.impressions();
        double a = r.getAlpha();

        double pLike    = FeedMath.smoothedRate(f.likes(),    imp, r.getPriorLike(),    a);
        double pComment = FeedMath.smoothedRate(f.comments(), imp, r.getPriorComment(), a);
        double pShare   = FeedMath.smoothedRate(f.shares(),   imp, r.getPriorShare(),   a);
        double pSave    = FeedMath.smoothedRate(f.saves(),    imp, r.getPriorSave(),    a);
        double pFollow  = r.getPriorFollow();
        double pComplete = fp.watch() > 0 ? (f.completionRate() > 0 ? f.completionRate() : r.getPriorComplete()) : 0;
        // Explicit negative pressure raises the hide probability; a quick exit is the complement of interest.
        double pHide = Math.min(1.0, FeedMath.smoothedRate(0, imp, r.getPriorHide(), a) + f.explicitNegative());
        double pSkip = Math.min(1.0, r.getPriorSkip() * (1.0 - 0.6 * f.topicRel()));

        double fresh = freshness(f.contentClass(), f.ageHours(), r);

        double social = r.getWSocial() * f.socialBoost() * fp.social();
        double base =
                  r.getWLike()          * pLike * fp.like()
                + r.getWComment()       * pComment * fp.comment()
                + r.getWShare()         * pShare * fp.share()
                + r.getWSave()          * pSave * fp.save()
                + r.getWCompleteWatch() * pComplete * fp.watch()
                + r.getWFollowAuthor()  * pFollow
                + r.getWTopic()         * f.topicRel() * fp.topic()
                + r.getWRelationship()  * f.relationshipRel() * fp.author()
                + r.getWFreshness()     * fresh
                + r.getWHide()          * pHide
                + r.getWSkip()          * pSkip
                + r.getWQualityRisk()   * f.qualityRisk();

        double explore = f.untested() ? r.getExploreBonus() / (1.0 + Math.max(0, imp)) : 0;
        double total = withSeen(base + social + explore, f.seen(), r);
        double without = withSeen(base + explore, f.seen(), r);
        return new Scored(total, without, pLike, pComment, pShare, pSave, pHide, pSkip, fresh);
    }

    // ── §12.4 ────────────────────────────────────────────────────────────────

    static Scored rules(Features f, FeedProperties.Ranking r) {
        double a = r.getAlpha();
        double imp = f.impressions();
        double events = f.likes() + 2.0 * f.comments() + 3.0 * f.shares() + 2.0 * f.saves();
        double prior = r.getPriorLike() + 2 * r.getPriorComment() + 3 * r.getPriorShare() + 2 * r.getPriorSave();
        double engagement = FeedMath.smoothedRate(events, imp, prior, a);
        double fresh = freshness(f.contentClass(), f.ageHours(), r);

        double base = r.getRuleTopic() * f.topicRel()
                + r.getRuleCreator() * Math.max(0, f.relationshipRel())
                + r.getRuleEngagement() * Math.log(1 + engagement * 100)
                + r.getRuleFreshness() * fresh
                - 8.0 * f.explicitNegative()
                - 6.0 * f.qualityRisk()
                + Math.min(0, f.relationshipRel()) * r.getRuleCreator();
        double explore = f.untested() ? r.getExploreBonus() / (1.0 + Math.max(0, imp)) : 0;
        double social = r.getRuleSocial() * f.socialBoost();
        return new Scored(withSeen(base + social + explore, f.seen(), r),
                withSeen(base + explore, f.seen(), r),
                0, 0, 0, 0, 0, 0, fresh);
    }

    // ── shared ───────────────────────────────────────────────────────────────

    /** A positive score keeps only {@code seenDamp} of itself; a negative one is left alone. */
    private static double withSeen(double score, boolean seen, FeedProperties.Ranking r) {
        return (seen && score > 0) ? score * r.getSeenDamp() : score;
    }

    public static double freshness(ContentClass c, double ageHours, FeedProperties.Ranking r) {
        return switch (c) {
            case BREAKING   -> FeedMath.freshness(ageHours, r.getHalfLifeBreaking());
            case DISCUSSION -> FeedMath.freshness(ageHours, r.getHalfLifeDiscussion());
            case REEL       -> FeedMath.freshness(ageHours, r.getHalfLifeReel());
            case RESEARCH, EVERGREEN ->
                    FeedMath.freshnessFloored(ageHours, r.getHalfLifeEvergreen(), r.getEvergreenFloor());
            default         -> FeedMath.freshness(ageHours, r.getHalfLifeGeneral());
        };
    }

    /** R(topic): learned long/short-term affinity, saturating, with a floor for followed topics. */
    public static double topicRelevance(double longTerm, double shortTerm, boolean followsTopic, boolean searchedRecently) {
        double learned = 1.0 - Math.exp(-(Math.max(0, longTerm) + 1.5 * Math.max(0, shortTerm)) / 6.0);
        double r = Math.max(learned, followsTopic ? 0.55 : 0);
        if (searchedRecently) r = Math.min(1.0, r + 0.15);   // temporary lift, never permanent (§9)
        return FeedMath.clamp01(r);
    }

    /** Creator/author affinity from the signed interaction counter, squashed into -1..1. */
    public static double creatorAffinity(long interactions) {
        double x = interactions >= 0 ? Math.log1p(interactions) / Math.log1p(60) : -Math.log1p(-interactions) / Math.log1p(10);
        return Math.max(-1.0, Math.min(1.0, x));
    }
}
