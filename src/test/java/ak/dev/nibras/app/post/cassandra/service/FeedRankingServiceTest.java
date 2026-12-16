package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.post.cassandra.service.FeedRankingService.RankSignals;
import ak.dev.nibras.app.post.cassandra.service.FeedRankingService.Scored;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit coverage for the rank terms added for negative-signal / seen /
 * exploration handling — pure scoring math, no Spring context needed.
 */
class FeedRankingServiceTest {

    private final FeedRankingService ranking = new FeedRankingService();
    private final Instant now = Instant.now();
    private final UUID viewer = UUID.randomUUID();

    private FeedItemResponse item(UUID id, UUID authorId, long views) {
        return new FeedItemResponse(id, authorId, null, "POST", "POST",
                "preview", null, null,
                10, 5, views, 2, 1,
                false, false, now.minusSeconds(3600));
    }

    @Test
    @DisplayName("a post the viewer already opened scores at the seenDamp fraction")
    void seenItemIsDamped() {
        UUID postId = UUID.randomUUID();
        UUID author = UUID.randomUUID();
        FeedItemResponse post = item(postId, author, 100);

        double unseen = ranking.score(post, "FOLLOWING", RankSignals.empty(viewer), now).score();
        double seen = ranking.score(post, "FOLLOWING",
                new RankSignals(viewer, Map.of(), Set.of(), Set.of(postId)), now).score();

        assertThat(seen).isCloseTo(unseen * FeedRankingService.SEEN_DAMP, within(1e-9));
        assertThat(seen).isLessThan(unseen);
    }

    @Test
    @DisplayName("explore candidates get the test-audience bonus, decaying with views")
    void exploreBonusDecaysWithViews() {
        UUID author = UUID.randomUUID();
        FeedItemResponse fresh = item(UUID.randomUUID(), author, 0);
        FeedItemResponse proven = item(UUID.randomUUID(), author, 1_000);

        // EXPLORE score = base·dampExplore + bonus/(1+views); FOLLOWING is
        // the undamped base — the bonus and dampening are both observable.
        double freshScore = ranking.score(fresh, "EXPLORE", RankSignals.empty(viewer), now).score();
        double freshAsFollowing = ranking.score(fresh, "FOLLOWING", RankSignals.empty(viewer), now).score();
        assertThat(freshScore)
                .isCloseTo(freshAsFollowing * FeedRankingService.DAMP_EXPLORE
                        + FeedRankingService.EXPLORE_BONUS, within(1e-6));

        // The same item with 1000 views gets only ~1/1000 of the lift.
        double provenScore = ranking.score(proven, "EXPLORE", RankSignals.empty(viewer), now).score();
        double provenAsFollowing = ranking.score(proven, "FOLLOWING", RankSignals.empty(viewer), now).score();
        assertThat(provenScore)
                .isCloseTo(provenAsFollowing * FeedRankingService.DAMP_EXPLORE
                        + FeedRankingService.EXPLORE_BONUS / 1001.0, within(1e-6));
    }

    @Test
    @DisplayName("negative affinity sinks an author's score instead of producing NaN")
    void negativeAffinityPenalizes() {
        UUID author = UUID.randomUUID();
        FeedItemResponse post = item(UUID.randomUUID(), author, 100);

        double neutral = ranking.score(post, "FOLLOWING", RankSignals.empty(viewer), now).score();
        double negative = ranking.score(post, "FOLLOWING",
                new RankSignals(viewer, Map.of(author, -6L), Set.of(), Set.of()), now).score();

        assertThat(negative).isNotNaN();
        assertThat(negative).isLessThan(neutral);
    }

    @Test
    @DisplayName("positive affinity still rewards; defaults stay sane on empty signals")
    void positiveAffinityAndDefaults() {
        UUID author = UUID.randomUUID();
        FeedItemResponse post = item(UUID.randomUUID(), author, 100);

        double neutral = ranking.score(post, "FOLLOWING", RankSignals.empty(viewer), now).score();
        double positive = ranking.score(post, "FOLLOWING",
                new RankSignals(viewer, Map.of(author, 20L), Set.of(), Set.of()), now).score();

        assertThat(positive).isGreaterThan(neutral);
        assertThat(neutral).isPositive().isNotNaN();
    }

    @Test
    @DisplayName("knob registry exposes the new tunables")
    void registryExposesNewKnobs() {
        Map<String, Object> registry = FeedRankingService.knobRegistry();
        assertThat(registry).containsKeys("SEEN_DAMP", "EXPLORE_BONUS");
        assertThat(FeedRankingService.Knobs.DEFAULTS.seenDamp())
                .isEqualTo(FeedRankingService.SEEN_DAMP);
        assertThat(FeedRankingService.Knobs.DEFAULTS.exploreBonus())
                .isEqualTo(FeedRankingService.EXPLORE_BONUS);
    }
}
