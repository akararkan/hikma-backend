package ak.dev.nibras.app.feed.core;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Value types of the Reels engine (spec §14). Pure data — no framework types. */
public final class ReelModels {

    private ReelModels() { }

    /** Where a candidate came from (§14.3). */
    public enum Source { EMBEDDING, FOLLOWED, SOCIAL, ITEM_ITEM, TOPIC, TRENDING, EXPLORATION }

    /** Aggregated, duration-normalised behaviour of one Reel across all viewers. */
    public record ReelStats(long qualifiedImpressions, long qualifiedViews, double watchRatioSum,
                            long completions, long replays, long fastSkips,
                            long likes, long comments, long shares, long saves, long follows,
                            long hides, long reports) {
        public static ReelStats empty() { return new ReelStats(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0); }
        public double avgWatchRatio() { return qualifiedViews <= 0 ? 0 : watchRatioSum / qualifiedViews; }
    }

    /** A Reel that survived retrieval + eligibility, with everything ranking and sequencing need. */
    public record ReelCandidate(UUID reelId, UUID creatorId, Integer topicId, String language,
                                long durationMs, Instant createdAt, Source source, int stage,
                                ReelStats stats, boolean viewerFollowsCreator,
                                double topicRel, double creatorAffinity, double socialBoost,
                                List<UUID> friendActors, int friendCount,
                                double qualityRisk, String dupKey, String clusterKey,
                                boolean newCreator) {
        public boolean friendActivity() { return friendCount > 0; }
        public boolean isLong(int longSec) { return durationMs > longSec * 1000L; }
    }

    public record RankedReel(ReelCandidate reel, double value) { }

    /** Per-viewer feed state: what was just served (§14.9) — persisted in Redis between batches. */
    public static final class ReelSession {
        public final java.util.LinkedList<UUID> recentCreators = new java.util.LinkedList<>();
        public final java.util.LinkedList<Integer> recentTopics = new java.util.LinkedList<>();
        public final java.util.LinkedList<Boolean> recentLong = new java.util.LinkedList<>();
        public final java.util.Set<UUID> served = new java.util.HashSet<>();
        public final java.util.Set<String> servedDup = new java.util.HashSet<>();
        public final java.util.Set<String> servedClusters = new java.util.HashSet<>();
        public int sinceFriend, sinceExploration, position;
        public boolean engaged;               // high completion/replay lately → looser topic-run cap
        public boolean sessionStarted;
    }
}
