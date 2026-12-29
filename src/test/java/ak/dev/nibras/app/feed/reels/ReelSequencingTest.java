package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.ReelModels.*;
import ak.dev.nibras.app.feed.core.SessionInterest.Signal;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance #20–#23: interest adaptation, no strong inference from one skip, creator spacing, friend slot. */
class ReelSequencingTest {

    private final FeedProperties props = new FeedProperties();
    private final FeedProperties.Reels cfg = props.getReels();
    private final Instant now = Instant.parse("2026-12-19T12:00:00Z");

    private ReelCandidate reel(UUID creator, Integer topic, Source src, double topicRel, int friends, boolean newCreator) {
        return new ReelCandidate(UUID.randomUUID(), creator, topic, "ckb", 25_000, now.minusSeconds(3600), src, 4,
                ReelStats.empty(), false, topicRel, 0, friends > 0 ? 0.5 : 0, friends > 0 ? List.of(UUID.randomUUID()) : List.of(),
                friends, 0, null, null, newCreator);
    }

    private List<RankedReel> rank(List<ReelCandidate> in) {
        ReelRanker.Baseline b = ReelRanker.Baseline.defaults(cfg);
        List<RankedReel> out = new ArrayList<>();
        for (ReelCandidate c : in) out.add(new RankedReel(c, ReelRanker.value(c, b, props, now)));
        out.sort(Comparator.comparingDouble(RankedReel::value).reversed());
        return out;
    }

    @Test @DisplayName("#20 three completions on a topic shape the next batch — but it stays diverse and has an exploration slot")
    void completionsAdaptButStayDiverse() {
        Map<Integer, Double> vec = new HashMap<>();
        for (int i = 0; i < 3; i++) vec = SessionInterest.update(vec, 7, Signal.COMPLETE, cfg.getSessionEmaAlpha(), 1.0);
        final Map<Integer, Double> session = vec;

        List<ReelCandidate> pool = new ArrayList<>();
        for (int i = 0; i < 14; i++) pool.add(reel(UUID.randomUUID(), 7, Source.EMBEDDING, SessionInterest.relevance(session, 7), 0, false));
        for (int i = 0; i < 14; i++) {
            int topic = 1 + i % 5;
            pool.add(reel(UUID.randomUUID(), topic, Source.TOPIC, SessionInterest.relevance(session, topic), 0, false));
        }
        pool.add(reel(UUID.randomUUID(), 9, Source.EXPLORATION, 0.6, 0, true));   // a promising new creator

        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        seq.sinceExploration = cfg.getExplorationSlotEvery() - 1;      // an exploration slot is due …
        seq.recentTopics.add(7); seq.recentTopics.add(7);               // … right after the viewer has been on topic 7
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(pool), 10, seq, cfg, Set.of(), cfg.getFillerFloor());

        assertThat(batch).hasSize(10);
        long topic7 = batch.stream().filter(c -> Integer.valueOf(7).equals(c.topicId())).count();
        assertThat(topic7).as("the batch reflects the new interest").isGreaterThanOrEqualTo(3);
        int run = 0, maxRun = 0;
        for (ReelCandidate c : batch) { run = Integer.valueOf(7).equals(c.topicId()) ? run + 1 : 0; maxRun = Math.max(maxRun, run); }
        assertThat(maxRun).as("topic run cap").isLessThanOrEqualTo(cfg.getMaxTopicRun());
        assertThat(batch.stream().map(ReelCandidate::topicId).distinct().count()).isGreaterThanOrEqualTo(3);
        assertThat(batch.get(0).topicId()).as("the exploration slot breaks out of the recent topic").isNotEqualTo(7);
        assertThat(batch.get(0).source()).isEqualTo(Source.EXPLORATION);
    }

    @Test @DisplayName("#20 a clearly engaged viewer may run a little longer on one topic, never beyond 5")
    void engagedViewerLooserCap() {
        List<ReelCandidate> pool = new ArrayList<>();
        for (int i = 0; i < 12; i++) pool.add(reel(UUID.randomUUID(), 7, Source.EMBEDDING, 0.9, 0, false));
        for (int i = 0; i < 6; i++) pool.add(reel(UUID.randomUUID(), 2 + i, Source.TOPIC, 0.1, 0, false));
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        seq.engaged = true;
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(pool), 10, seq, cfg, Set.of(), cfg.getFillerFloor());
        int run = 0, maxRun = 0;
        for (ReelCandidate c : batch) { run = Integer.valueOf(7).equals(c.topicId()) ? run + 1 : 0; maxRun = Math.max(maxRun, run); }
        assertThat(maxRun).isLessThanOrEqualTo(cfg.getMaxTopicRunEngaged());
        assertThat(maxRun).isGreaterThan(cfg.getMaxTopicRun() - 1);
    }

    @Test @DisplayName("#21 one fast skip makes no strong negative inference")
    void singleFastSkipIsGentle() {
        Map<Integer, Double> vec = new HashMap<>();
        for (int i = 0; i < 3; i++) vec = SessionInterest.update(vec, 7, Signal.COMPLETE, cfg.getSessionEmaAlpha(), 1.0);
        double before = vec.get(7);
        var d = ReelEventRules.derive(500, 25_000, 0, false, cfg);
        assertThat(d.fastSkip()).isTrue();
        Map<Integer, Double> after = SessionInterest.update(vec, 7, ReelEventRules.signalOf(d), cfg.getSessionEmaAlpha(), 1.0);

        assertThat(after.get(7)).isGreaterThan(0.5);                                  // the interest survives
        assertThat(before - after.get(7)).isLessThan(0.2);                            // …and moved only a little
        assertThat(SessionInterest.relevance(after, 7)).isGreaterThan(0.4);
        assertThat(ReelEventRules.strong(ReelEventRules.signalOf(d))).isFalse();      // does not even invalidate the cached batch
        // an explicit hide, by contrast, is decisive
        Map<Integer, Double> hidden = SessionInterest.update(vec, 7, Signal.HIDE, cfg.getSessionEmaAlpha(), 1.0);
        assertThat(hidden.get(7)).isLessThan(after.get(7));
    }

    @Test @DisplayName("#22 two Reels from one creator are never consecutive, and at most 2 per 10")
    void creatorSpacing() {
        UUID busy = UUID.randomUUID();
        List<ReelCandidate> pool = new ArrayList<>();
        for (int i = 0; i < 6; i++) pool.add(reel(busy, 1 + i, Source.EMBEDDING, 0.9, 0, false));     // best-scoring, all one creator
        for (int i = 0; i < 8; i++) pool.add(reel(UUID.randomUUID(), 10 + i, Source.TOPIC, 0.2, 0, false));
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(pool), 10, seq, cfg, Set.of(), cfg.getFillerFloor());

        for (int i = 1; i < batch.size(); i++) assertThat(batch.get(i).creatorId()).isNotEqualTo(batch.get(i - 1).creatorId());
        assertThat(batch.stream().filter(c -> c.creatorId().equals(busy)).count()).isLessThanOrEqualTo(2);
    }

    @Test @DisplayName("#22 …also across the batch boundary (continues from the session's last creators)")
    void creatorSpacingAcrossBatches() {
        UUID busy = UUID.randomUUID();
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        seq.recentCreators.add(busy);
        List<ReelCandidate> pool = List.of(reel(busy, 1, Source.EMBEDDING, 0.9, 0, false),
                reel(UUID.randomUUID(), 2, Source.TOPIC, 0.1, 0, false));
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(pool), 2, seq, cfg, Set.of(), cfg.getFillerFloor());
        assertThat(batch).hasSize(2);
        assertThat(batch.get(0).creatorId()).as("the batch cannot open with the creator just served").isNotEqualTo(busy);
    }

    @Test @DisplayName("#23 a Reel a followed friend liked shows the friend strip and takes the friend slot within caps")
    void friendReelGetsStripAndSlot() {
        // — the strip: assembled by the same privacy-filtered path as posts —
        Actor sara = new Actor(UUID.randomUUID(), "Sara", null, RelationshipTier.FOLLOWING, 0.7);
        Actor omar = new Actor(UUID.randomUUID(), "Omar", null, RelationshipTier.MUTUAL, 0.5);
        Actor lina = new Actor(UUID.randomUUID(), "Lina", null, RelationshipTier.FOLLOWING, 0.3);
        List<EligibleAction> acts = new ArrayList<>();
        for (Actor a : List.of(sara, omar, lina)) {
            acts.add(new EligibleAction(new SocialAction(UUID.randomUUID(), a.id(), ActionType.LIKE, false, null, null,
                    now.minusSeconds(600)), a));
        }
        StoryDecision d = StoryAssembler.assemble(acts, false, true, ContentClass.REEL, now, props.getSocial());
        assertThat(d.type()).isEqualTo(StoryType.FRIEND_REEL_ACTIVITY);
        assertThat(d.headlineActors()).extracting(Actor::displayName).containsExactly("Sara", "Omar");   // "Sara and 2 others"
        assertThat(d.totalActorCount()).isEqualTo(3);
        assertThat(ReelEngineService.primary(d.primary())).isEqualTo("LIKED");

        // — the slot: the friend Reel is the WORST-ranked, yet gets the friend slot when it is due —
        ReelCandidate friend = reel(UUID.randomUUID(), 3, Source.SOCIAL, 0.0, d.totalActorCount(), false);
        List<ReelCandidate> pool = new ArrayList<>(List.of(friend));
        for (int i = 0; i < 9; i++) pool.add(reel(UUID.randomUUID(), 10 + i, Source.EMBEDDING, 0.8, 0, false));
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        seq.sinceFriend = cfg.getFriendSlotEvery() - 1;
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(pool), 6, seq, cfg, Set.of(), -10);
        assertThat(batch.get(0).reelId()).isEqualTo(friend.reelId());
        assertThat(batch.stream().filter(ReelCandidate::friendActivity)).hasSize(1);                    // not more than the cap allows

        // reason codes carry the friend context
        assertThat(ReelEngineService.reasonCodes(friend, EnumSet.of(Source.SOCIAL), d)).contains("FRIEND_ACTIVITY", "FRIEND_LIKED");
    }

    @Test @DisplayName("§14.9 a viewer who already watched everything gets an empty batch (all caught up), not filler")
    void noFiller() {
        List<ReelCandidate> pool = List.of(reel(UUID.randomUUID(), 1, Source.TOPIC, 0.5, 0, false));
        Set<UUID> watched = Set.of(pool.get(0).reelId());
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        assertThat(ReelSequencer.sequence(rank(pool), 10, seq, cfg, watched, cfg.getFillerFloor())).isEmpty();
    }

    @Test @DisplayName("§14.9 near-duplicates (same media hash) and same-news clusters are not stacked in one batch")
    void duplicatesAndClusters() {
        ReelCandidate a = withKeys(reel(UUID.randomUUID(), 1, Source.TOPIC, 0.9, 0, false), "hash1", "gaza");
        ReelCandidate dup = withKeys(reel(UUID.randomUUID(), 2, Source.TOPIC, 0.8, 0, false), "hash1", null);
        ReelCandidate sameEvent = withKeys(reel(UUID.randomUUID(), 3, Source.TOPIC, 0.7, 0, false), null, "gaza");
        ReelCandidate other = withKeys(reel(UUID.randomUUID(), 4, Source.TOPIC, 0.6, 0, false), "hash2", "hajj");
        ReelSession seq = new ReelSession();
        seq.sessionStarted = true;
        List<ReelCandidate> batch = ReelSequencer.sequence(rank(List.of(a, dup, sameEvent, other)), 4, seq, cfg, Set.of(), -10);
        assertThat(batch).extracting(ReelCandidate::reelId).containsExactlyInAnyOrder(a.reelId(), other.reelId());
    }

    private static ReelCandidate withKeys(ReelCandidate c, String dup, String cluster) {
        return new ReelCandidate(c.reelId(), c.creatorId(), c.topicId(), c.language(), c.durationMs(), c.createdAt(),
                c.source(), c.stage(), c.stats(), c.viewerFollowsCreator(), c.topicRel(), c.creatorAffinity(),
                c.socialBoost(), c.friendActors(), c.friendCount(), c.qualityRisk(), dup, cluster, c.newCreator());
    }
}
