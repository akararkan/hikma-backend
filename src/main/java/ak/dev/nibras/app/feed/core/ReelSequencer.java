package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelModels.RankedReel;
import ak.dev.nibras.app.feed.core.ReelModels.ReelCandidate;
import ak.dev.nibras.app.feed.core.ReelModels.ReelSession;
import ak.dev.nibras.app.feed.core.ReelModels.Source;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Sequencing and diversity inside a Reels batch (spec §14.9, §14.8). Takes the top of the
 * full ranker (≈50) and lays out {@code batchSize} Reels so a run of the single best topic
 * or creator never becomes the whole feed.
 *
 * <ul>
 *   <li>no two consecutive Reels from one creator; at most 2 per creator in any 10;</li>
 *   <li>topic run ≤ 3 (≤ 5 while the viewer is clearly engaged);</li>
 *   <li>never a long run of Reels over 60 s;</li>
 *   <li>an exploration slot about every 6 Reels (new creator / different topic);</li>
 *   <li>a friend slot about every 6th Reel when a friend-activity Reel qualifies;</li>
 *   <li>no repeats of the same Reel, a near-duplicate ({@code dupKey}) or the same news
 *       cluster within the session / retention window;</li>
 *   <li>a high-confidence Reel early in a session, then variety.</li>
 * </ul>
 * The caller's {@link ReelSession} is updated in place so the next batch continues cleanly.
 */
public final class ReelSequencer {

    private ReelSequencer() { }

    public static List<ReelCandidate> sequence(List<RankedReel> ranked, int batchSize,
                                               ReelSession st, FeedProperties.Reels cfg,
                                               Set<UUID> seenInRetention, double minFillerValue) {
        List<RankedReel> pool = new ArrayList<>(ranked);
        List<ReelCandidate> out = new ArrayList<>(batchSize);

        while (out.size() < batchSize && !pool.isEmpty()) {
            int position = st.position + out.size();
            boolean wantFriend = st.sinceFriend >= cfg.getFriendSlotEvery() - 1;
            boolean wantExplore = st.sinceExploration >= cfg.getExplorationSlotEvery() - 1;
            boolean firstOfSession = !st.sessionStarted && out.isEmpty();

            RankedReel pick = null;

            // 1) a high-confidence Reel opens the session — it establishes satisfaction
            if (firstOfSession) {
                pick = firstAllowed(pool, st, cfg, seenInRetention, out, null);
            }
            // 2) the friend slot
            if (pick == null && wantFriend) {
                pick = firstAllowed(pool, st, cfg, seenInRetention, out, r -> r.reel().friendActivity());
            }
            // 3) the exploration slot
            boolean exploreSlot = false;
            if (pick == null && wantExplore) {
                // genuine exploration first (test-pool / new creators), then at least a different topic
                pick = firstAllowed(pool, st, cfg, seenInRetention, out,
                        r -> r.reel().source() == Source.EXPLORATION || r.reel().newCreator());
                if (pick == null) {
                    pick = firstAllowed(pool, st, cfg, seenInRetention, out, r -> !recentTopic(st, out, r.reel().topicId()));
                }
                exploreSlot = pick != null;
            }
            // 4) otherwise the best that satisfies the sequencing rules
            if (pick == null) pick = firstAllowed(pool, st, cfg, seenInRetention, out, null);
            if (pick == null) break;   // nothing left that obeys the rules → short batch, never filler

            // filler floor: below it the user has run out of good content (caller shows "all caught up")
            if (pick.value() < minFillerValue && !out.isEmpty()) break;

            pool.remove(pick);
            out.add(pick.reel());
            commit(pick.reel(), st, cfg);
            if (exploreSlot) st.sinceExploration = 0;     // the slot was spent, whatever filled it
        }
        st.sessionStarted = st.sessionStarted || !out.isEmpty();
        return out;
    }

    private interface Pred { boolean test(RankedReel r); }

    private static RankedReel firstAllowed(List<RankedReel> pool, ReelSession st, FeedProperties.Reels cfg,
                                           Set<UUID> seen, List<ReelCandidate> out, Pred extra) {
        for (RankedReel r : pool) {
            if (extra != null && !extra.test(r)) continue;
            if (allowed(r.reel(), st, cfg, seen, out)) return r;
        }
        return null;
    }

    static boolean allowed(ReelCandidate c, ReelSession st, FeedProperties.Reels cfg,
                           Set<UUID> seenInRetention, List<ReelCandidate> out) {
        if (st.served.contains(c.reelId()) || (seenInRetention != null && seenInRetention.contains(c.reelId()))) return false;
        if (c.dupKey() != null && st.servedDup.contains(c.dupKey())) return false;
        if (c.clusterKey() != null && st.servedClusters.contains(c.clusterKey())) return false;
        for (ReelCandidate o : out) {                         // same batch
            if (c.dupKey() != null && c.dupKey().equals(o.dupKey())) return false;
            if (c.clusterKey() != null && c.clusterKey().equals(o.clusterKey())) return false;
        }

        List<UUID> creators = recentCreators(st, out, 10);
        if (!creators.isEmpty() && Objects.equals(creators.get(creators.size() - 1), c.creatorId())) return false;
        int perCreator = 0;
        for (UUID u : creators) if (u != null && u.equals(c.creatorId())) perCreator++;
        if (perCreator >= cfg.getMaxPerCreatorInTen()) return false;

        // topic run
        int cap = st.engaged ? cfg.getMaxTopicRunEngaged() : cfg.getMaxTopicRun();
        if (c.topicId() != null && topicRun(st, out, c.topicId()) >= cap) return false;

        // long-run limit
        if (c.isLong(cfg.getLongReelSec()) && longRun(st, out) >= cfg.getMaxLongRun()) return false;
        return true;
    }

    private static void commit(ReelCandidate c, ReelSession st, FeedProperties.Reels cfg) {
        st.served.add(c.reelId());
        if (c.dupKey() != null) st.servedDup.add(c.dupKey());
        if (c.clusterKey() != null) st.servedClusters.add(c.clusterKey());
        st.recentCreators.addLast(c.creatorId());
        st.recentTopics.addLast(c.topicId());
        st.recentLong.addLast(c.isLong(cfg.getLongReelSec()));
        while (st.recentCreators.size() > 10) st.recentCreators.removeFirst();
        while (st.recentTopics.size() > 10) st.recentTopics.removeFirst();
        while (st.recentLong.size() > 10) st.recentLong.removeFirst();
        st.position++;
        st.sinceFriend = c.friendActivity() ? 0 : st.sinceFriend + 1;
        boolean explored = c.source() == Source.EXPLORATION || c.newCreator();
        st.sinceExploration = explored ? 0 : st.sinceExploration + 1;
    }

    // ── window helpers over (session history + this batch) ────────────────────

    private static List<UUID> recentCreators(ReelSession st, List<ReelCandidate> out, int n) {
        List<UUID> all = new ArrayList<>(st.recentCreators);
        for (ReelCandidate c : out) all.add(c.creatorId());
        return all.subList(Math.max(0, all.size() - n), all.size());
    }

    private static int topicRun(ReelSession st, List<ReelCandidate> out, Integer topic) {
        List<Integer> all = new ArrayList<>(st.recentTopics);
        for (ReelCandidate c : out) all.add(c.topicId());
        int run = 0;
        for (int i = all.size() - 1; i >= 0 && Objects.equals(all.get(i), topic); i--) run++;
        return run;
    }

    private static boolean recentTopic(ReelSession st, List<ReelCandidate> out, Integer topic) {
        if (topic == null) return false;
        List<Integer> all = new ArrayList<>(st.recentTopics);
        for (ReelCandidate c : out) all.add(c.topicId());
        for (int i = Math.max(0, all.size() - 3); i < all.size(); i++) if (topic.equals(all.get(i))) return true;
        return false;
    }

    private static int longRun(ReelSession st, List<ReelCandidate> out) {
        List<Boolean> all = new ArrayList<>(st.recentLong);
        for (ReelCandidate c : out) all.add(c.durationMs() > 60_000L);
        int run = 0;
        for (int i = all.size() - 1; i >= 0 && Boolean.TRUE.equals(all.get(i)); i--) run++;
        return run;
    }
}
