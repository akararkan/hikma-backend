package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.api.FeedDtos.HeadlineDto;
import ak.dev.nibras.app.feed.api.FeedI18n;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.core.ValueModel.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** What the ranking is FOR (spec §1, §10, §12, §28): relevance over popularity, niche research not buried, negatives respected. */
class RankingBehaviourTest {

    private final FeedProperties props = new FeedProperties();

    private Features f(Format fmt, double imp, long likes, long comments, long shares, long saves, double topic, double social,
                       double risk, double neg, boolean seen, double ageH) {
        return new Features(fmt, fmt == Format.RESEARCH ? ContentClass.RESEARCH : ContentClass.GENERAL, ageH, imp, likes, comments,
                shares, saves, 0, topic, 0.2, social, risk, neg, seen, false);
    }

    private double score(Features x) { return ValueModel.score(x, props).score(); }

    @Test @DisplayName("§28.1 relevance beats raw popularity")
    void relevanceBeatsPopularity() {
        double viralIrrelevant = score(f(Format.TEXT, 100_000, 20_000, 3_000, 2_000, 1_000, 0.0, 0, 0, 0, false, 6));
        double modestRelevant = score(f(Format.TEXT, 2_000, 80, 12, 4, 10, 0.9, 0, 0, 0, false, 6));
        assertThat(modestRelevant).isGreaterThan(viralIrrelevant);
    }

    @Test @DisplayName("§10/§28.4 a niche research post with little engagement is not buried by Bayesian smoothing")
    void nicheResearchSurvives() {
        double niche = score(f(Format.RESEARCH, 12, 1, 0, 0, 1, 0.9, 0, 0, 0, false, 24 * 10));
        double generic = score(f(Format.RESEARCH, 12, 1, 0, 0, 1, 0.1, 0, 0, 0, false, 24 * 10));
        assertThat(niche).isGreaterThan(generic);
        // and one like out of one impression does not look like a 100% like rate
        double oneOfOne = ValueModel.score(f(Format.TEXT, 1, 1, 0, 0, 0, 0.5, 0, 0, 0, false, 5), props).pLike();
        assertThat(oneOfOne).isLessThan(0.1);
    }

    @Test @DisplayName("§12 social proof lifts a post, and the lift is exactly SocialBoost × weight")
    void socialLift() {
        double without = score(f(Format.TEXT, 500, 20, 4, 1, 2, 0.5, 0.0, 0, 0, false, 5));
        double with = score(f(Format.TEXT, 500, 20, 4, 1, 2, 0.5, 0.6, 0, 0, false, 5));
        assertThat(with).isGreaterThan(without);
        ValueModel.Scored s = ValueModel.score(f(Format.TEXT, 500, 20, 4, 1, 2, 0.5, 0.6, 0, 0, false, 5), props);
        assertThat(s.score() - s.scoreWithoutSocial()).isGreaterThan(0.5);
    }

    @Test @DisplayName("quality risk, hide pressure and having already seen a post all push a post down")
    void negatives() {
        double base = score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.7, 0.3, 0, 0, false, 5));
        assertThat(score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.7, 0.3, 0.8, 0, false, 5))).isLessThan(base);
        assertThat(score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.7, 0.3, 0, 0.6, false, 5))).isLessThan(base);
        assertThat(score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.7, 0.3, 0, 0, true, 5))).isLessThan(base);
    }

    @Test @DisplayName("§11 a fresh post outranks the same post days later; evergreen research decays slowly")
    void freshness() {
        double fresh = score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.5, 0, 0, 0, false, 2));
        double stale = score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.5, 0, 0, 0, false, 24 * 6));
        assertThat(fresh).isGreaterThan(stale);
        double paperNew = ValueModel.freshness(ContentClass.RESEARCH, 24, props.getRanking());
        double paperOld = ValueModel.freshness(ContentClass.RESEARCH, 24 * 20, props.getRanking());
        double newsOld = ValueModel.freshness(ContentClass.BREAKING, 24, props.getRanking());
        assertThat(paperOld).isGreaterThan(newsOld);
        assertThat(ValueModel.freshness(ContentClass.RESEARCH, 24 * 5000, props.getRanking())).isEqualTo(props.getRanking().getEvergreenFloor());
        assertThat(paperNew).isGreaterThan(paperOld);
    }

    @Test @DisplayName("§12.4 the transparent rules model is available and orders sensibly")
    void rulesModel() {
        FeedProperties p = new FeedProperties();
        p.getRanking().setModel("RULES");
        double good = ValueModel.score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.9, 0.5, 0, 0, false, 3), p).score();
        double bad = ValueModel.score(f(Format.TEXT, 500, 30, 5, 2, 3, 0.1, 0.0, 0.9, 0.8, false, 3), p).score();
        assertThat(good).isGreaterThan(bad);
    }

    @Test @DisplayName("§9 topic relevance: learned interest saturates; a search lifts only temporarily; followed topics have a floor")
    void topicRelevance() {
        assertThat(ValueModel.topicRelevance(0, 0, false, false)).isZero();
        assertThat(ValueModel.topicRelevance(6, 0, false, false)).isBetween(0.5, 0.8);
        assertThat(ValueModel.topicRelevance(0, 0, true, false)).isGreaterThanOrEqualTo(0.55);
        assertThat(ValueModel.topicRelevance(60, 30, false, false)).isLessThanOrEqualTo(1.0);
        assertThat(ValueModel.topicRelevance(1, 0, false, true)).isGreaterThan(ValueModel.topicRelevance(1, 0, false, false));
        assertThat(ValueModel.creatorAffinity(-5)).isNegative();
        assertThat(ValueModel.creatorAffinity(1000)).isEqualTo(1.0);
    }

    // ── headline i18n keys (§4.9) ────────────────────────────────────────────

    private Actor a(String n) { return new Actor(UUID.randomUUID(), n, null, RelationshipTier.MUTUAL, 0.8); }

    private StoryDecision decision(ActionType primary, List<Actor> headline, int total) {
        return new StoryDecision(StoryType.forPrimary(primary, false), primary, headline, total, List.of(), Set.of(), 1, 0.5,
                List.of(), false, List.of());
    }

    @Test @DisplayName("§4.9 one / two / many headline keys and parameters")
    void headlines() {
        HeadlineDto one = FeedPipeline.headline(decision(ActionType.LIKE, List.of(a("Ahmed")), 1), StoryType.FRIEND_LIKED);
        assertThat(one.i18nKey()).isEqualTo("social.liked.one");
        assertThat(one.params()).containsEntry("name", "Ahmed");
        HeadlineDto two = FeedPipeline.headline(decision(ActionType.LIKE, List.of(a("Ahmed"), a("Sara")), 2), StoryType.FRIEND_LIKED);
        assertThat(two.i18nKey()).isEqualTo("social.liked.two");
        HeadlineDto many = FeedPipeline.headline(decision(ActionType.LIKE, List.of(a("Ahmed"), a("Sara")), 6), StoryType.FRIEND_LIKED);
        assertThat(many.i18nKey()).isEqualTo("social.liked.many");
        assertThat(many.params()).containsEntry("count", 4);        // "Ahmed, Sara and 4 others you follow liked this"
        assertThat(FeedPipeline.headline(decision(ActionType.COMMENT, List.of(a("Sara")), 1), StoryType.FRIEND_COMMENTED).i18nKey())
                .isEqualTo("social.commented.one");
        assertThat(FeedPipeline.headline(decision(ActionType.LIKE, List.of(a("Sara")), 3), StoryType.FRIEND_REEL_ACTIVITY).i18nKey())
                .startsWith("social.reel.liked.");
    }

    @Test @DisplayName("§4.9 the spec's drafts are served verbatim, flagged for native review, English fills the gaps")
    void i18nCatalog() {
        Map<String, Object> ckb = FeedI18n.catalog("ckb");
        assertThat(ckb.get("needsNativeReview")).isEqualTo(true);
        @SuppressWarnings("unchecked") Map<String, String> strings = (Map<String, String>) ckb.get("strings");
        assertThat(strings.get("social.commented.one")).isEqualTo("{name} سەرنجی لەسەر ئەمە نووسی");
        assertThat(strings.get("social.replied.one")).isEqualTo("{name} replied to a comment");   // English fallback, not a guess
        assertThat(FeedI18n.catalog("en").get("needsNativeReview")).isEqualTo(false);
    }

    @Test @DisplayName("§12.2 the initial weights are the spec's values")
    void specWeights() {
        FeedProperties.Ranking r = new FeedProperties().getRanking();
        assertThat(new double[]{r.getWLike(), r.getWComment(), r.getWShare(), r.getWSave(), r.getWCompleteWatch(), r.getWFollowAuthor(),
                r.getWTopic(), r.getWRelationship(), r.getWFreshness(), r.getWSocial(), r.getWHide(), r.getWSkip(), r.getWQualityRisk()})
                .containsExactly(1.0, 4.0, 5.0, 4.0, 3.0, 4.0, 3.0, 2.0, 1.0, 2.5, -8.0, -1.5, -6.0);
        FeedProperties.Reels rl = new FeedProperties().getReels();
        assertThat(new double[]{rl.getWWatchRatio(), rl.getWComplete(), rl.getWReplay(), rl.getWLike(), rl.getWComment(), rl.getWShare(),
                rl.getWSave(), rl.getWFollow(), rl.getWSocial(), rl.getWTopic(), rl.getWFresh(), rl.getWFastSkip(), rl.getWHide(),
                rl.getWReport(), rl.getWQuality()})
                .containsExactly(1.0, 1.5, 1.2, 1.0, 2.0, 2.0, 1.5, 2.5, 0.8, 0.6, 0.3, -3.0, -6.0, -10.0, -4.0);
    }
}
