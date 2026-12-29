package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.ReelModels.Source;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.knowledge.topics.TopicFollowStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.repository.ReelsByDayRepository;
import ak.dev.nibras.app.post.cassandra.service.PostTopicIndex;
import ak.dev.nibras.app.post.cassandra.service.ReelFeedService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;

/**
 * Candidate retrieval for the Reels pipeline (spec §14.3): seven independent sources, each capped at its
 * configured share of the retrieval pool, merged and de-duplicated. Every source fails soft to an empty list —
 * one broken source never fails the feed.
 *
 * <ol>
 *   <li><b>EMBEDDING</b> — nearest Reels to the viewer's long- and short-term interest vectors.
 *       <i>pgvector / Qdrant / FAISS are not installed on this platform</i>, so this is an in-application
 *       sparse-vector retrieval: the viewer vector is {@code long_term + 1.5·short_term + session EMA} over topic
 *       ids, a Reel's vector is one-hot on its topic, and similarity is the cosine of the two — computed over the
 *       recent {@code reels_by_day} pool. The interface is the same one a vector index would serve, so swapping
 *       it in later touches only this method;</li>
 *   <li><b>FOLLOWED</b> — recent Reels of followed creators;</li>
 *   <li><b>SOCIAL</b> — Reels that the viewer's strongest actors liked / commented on / shared (privacy is applied
 *       later by {@code SocialContextService}; a Reel without a surviving friend action is not served for this
 *       reason);</li>
 *   <li><b>ITEM_ITEM</b> — Reels sharing topic or creator with ones the viewer completed or replayed;</li>
 *   <li><b>TOPIC</b> — followed and learned topics via {@code posts_by_topic};</li>
 *   <li><b>TRENDING</b> — the engagement-ranked pool of {@link ReelFeedService#forYouReels}, language-matching first;</li>
 *   <li><b>EXPLORATION</b> — Reels in test-pool stages 1–3 (§14.6); admission to the viewer is decided later by
 *       {@code TestPoolPolicy.admits}.</li>
 * </ol>
 * For a new viewer the shares shift toward interests, trending and exploration (§14.7).
 */
@Slf4j
@Component
public class ReelRetrieval {

    private static final long POOL_TTL_MS = 20_000;

    /** Everything retrieval needs to know about the viewer. */
    public record Viewer(UUID id, Graph graph, Map<Integer, TopicScoreStore.Score> topicScores,
                         Set<Integer> followedTopics, Map<Integer, Double> sessionInterest, String language,
                         boolean coldStart) { }

    /** Merged result: every candidate id with the sources that proposed it, plus what was loaded on the way. */
    public record Retrieved(Map<UUID, EnumSet<Source>> sources, Map<UUID, ReelMeta> metas) {
        /** The metadata cache is shared by sources that now run in parallel, so it is concurrent. */
        public static Retrieved empty() { return new Retrieved(new LinkedHashMap<>(), new java.util.concurrent.ConcurrentHashMap<>()); }
    }

    private final FeedProperties props;
    private final ReelsByDayRepository reelsByDay;
    private final ReelFeedService reelFeed;
    private final ReelCatalog catalog;
    private final ReelStore store;
    private final SocialActivityStore activity;
    private final RelationshipService relationships;
    private final TopicScoreStore topics;
    private final TopicFollowStore topicFollows;
    private final PostTopicIndex topicIndex;

    private volatile long poolLoadedAt;
    private volatile List<ReelsByDayEntity> poolCache = List.of();

    public ReelRetrieval(FeedProperties props, ReelsByDayRepository reelsByDay, ReelFeedService reelFeed,
                         ReelCatalog catalog, ReelStore store, SocialActivityStore activity,
                         RelationshipService relationships, TopicScoreStore topics, TopicFollowStore topicFollows,
                         PostTopicIndex topicIndex) {
        this.props = props; this.reelsByDay = reelsByDay; this.reelFeed = reelFeed; this.catalog = catalog;
        this.store = store; this.activity = activity; this.relationships = relationships; this.topics = topics;
        this.topicFollows = topicFollows; this.topicIndex = topicIndex;
    }

    /** Source shares of the pool: configured shares, or the cold-start mix (§14.7). */
    public Map<Source, Double> shares(boolean coldStart) {
        FeedProperties.Reels r = props.getReels();
        Map<Source, Double> m = new EnumMap<>(Source.class);
        if (!coldStart) {
            m.put(Source.EMBEDDING, r.getShareEmbedding()); m.put(Source.FOLLOWED, r.getShareFollowed());
            m.put(Source.SOCIAL, r.getShareSocial());       m.put(Source.ITEM_ITEM, r.getShareItemItem());
            m.put(Source.TOPIC, r.getShareTopic());         m.put(Source.TRENDING, r.getShareTrending());
            m.put(Source.EXPLORATION, r.getShareExplore());
        } else {
            double explore = Math.max(r.getShareExplore(), r.getColdStartExploration());
            m.put(Source.EXPLORATION, explore);
            m.put(Source.TRENDING, 0.22);
            m.put(Source.TOPIC, 0.25);
            m.put(Source.EMBEDDING, 0.05);
            m.put(Source.FOLLOWED, 0.08);
            m.put(Source.SOCIAL, 0.05);
            m.put(Source.ITEM_ITEM, 0.0);
        }
        return m;
    }

    public Retrieved retrieve(Viewer v) {
        int max = props.getReels().getRetrievalMax();
        Map<Source, Double> shares = shares(v.coldStart());
        Retrieved out = Retrieved.empty();

        // The sources are independent reads (Cassandra / Postgres), so they run in parallel (perf: the sum of seven
        // sequential reads became the slowest one). They are MERGED in the fixed priority order below, so a Reel
        // proposed by several sources keeps all of them and the best one labels it, exactly as before.
        Map<Source, java.util.concurrent.CompletableFuture<List<UUID>>> f = new java.util.EnumMap<>(Source.class);
        f.put(Source.FOLLOWED, go(Source.FOLLOWED, () -> followed(v, quota(shares, Source.FOLLOWED, max))));
        f.put(Source.SOCIAL, go(Source.SOCIAL, () -> social(v, quota(shares, Source.SOCIAL, max))));
        f.put(Source.EMBEDDING, go(Source.EMBEDDING, () -> embedding(v, quota(shares, Source.EMBEDDING, max), out)));
        f.put(Source.TOPIC, go(Source.TOPIC, () -> topic(v, quota(shares, Source.TOPIC, max), out)));
        f.put(Source.ITEM_ITEM, go(Source.ITEM_ITEM, () -> itemItem(v, quota(shares, Source.ITEM_ITEM, max), out)));
        f.put(Source.TRENDING, go(Source.TRENDING, () -> trending(v, quota(shares, Source.TRENDING, max), out)));
        f.put(Source.EXPLORATION, go(Source.EXPLORATION, () -> exploration(v, quota(shares, Source.EXPLORATION, max))));
        for (Source s : List.of(Source.FOLLOWED, Source.SOCIAL, Source.EMBEDDING, Source.TOPIC, Source.ITEM_ITEM,
                Source.TRENDING, Source.EXPLORATION)) {
            add(out, s, f.get(s).join());
        }
        return out;
    }

    /**
     * A DEDICATED pool for the retrieval sources. The first attempt used the JVM common pool and deadlocked under
     * load: some sources wait on other common-pool tasks, so seven parallel sources starved the pool. Nothing in the
     * sources waits on this pool, so it cannot starve itself; the queue is bounded by the callers (feed requests).
     */
    private static final java.util.concurrent.ExecutorService SOURCES = java.util.concurrent.Executors.newFixedThreadPool(
            Math.max(8, Runtime.getRuntime().availableProcessors()), new java.util.concurrent.ThreadFactory() {
                private final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                @Override public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "reel-retrieval-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            });

    private java.util.concurrent.CompletableFuture<List<UUID>> go(Source s, Supplier<List<UUID>> f) {
        return java.util.concurrent.CompletableFuture.supplyAsync(() -> safe(s, f), SOURCES);
    }

    private static int quota(Map<Source, Double> shares, Source s, int max) {
        return (int) Math.max(0, Math.round(shares.getOrDefault(s, 0.0) * max));
    }

    private static void add(Retrieved out, Source s, List<UUID> ids) {
        for (UUID id : ids) out.sources().computeIfAbsent(id, k -> EnumSet.noneOf(Source.class)).add(s);
    }

    private <T> List<UUID> safe(Source s, Supplier<List<UUID>> f) {
        long t0 = System.nanoTime();
        try {
            List<UUID> l = f.get();
            return l == null ? List.of() : l;
        } catch (Exception e) {
            log.debug("[REELS] retrieval source {} unavailable: {}", s, e.getMessage());
            return List.of();
        } finally {
            // per-source latency (perf work): which retrieval source costs what
            io.micrometer.core.instrument.Metrics.timer("feed.reels.source", "source", s.name())
                    .record(System.nanoTime() - t0, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }

    // ── 1. embedding substitute ──────────────────────────────────────────────

    List<UUID> embedding(Viewer v, int quota, Retrieved acc) {
        if (quota <= 0) return List.of();
        Map<Integer, Double> vec = viewerVector(v);
        double norm = Math.sqrt(vec.values().stream().mapToDouble(x -> x * x).sum());
        if (norm <= 0) return List.of();
        List<ReelsByDayEntity> pool = pool();
        Map<UUID, ReelMeta> metas = load(acc, pool.stream().map(ReelsByDayEntity::getPostId).toList());
        List<Map.Entry<UUID, Double>> scored = new ArrayList<>();
        for (ReelsByDayEntity e : pool) {
            ReelMeta m = metas.get(e.getPostId());
            if (m == null || m.topicId() == null) continue;
            double w = vec.getOrDefault(m.topicId(), 0.0);
            if (w <= 0) continue;
            scored.add(Map.entry(m.id(), w / norm));             // cosine with a one-hot item vector
        }
        scored.sort(Map.Entry.<UUID, Double>comparingByValue().reversed());
        return top(scored, quota);
    }

    /** {@code long_term + 1.5·short_term + session EMA} over topics — the "user tower" of the substitute. */
    static Map<Integer, Double> viewerVector(Viewer v) {
        Map<Integer, Double> vec = new HashMap<>();
        v.topicScores().forEach((t, s) -> {
            double w = Math.max(0, s.longTerm()) + 1.5 * Math.max(0, s.shortTerm());
            if (w > 0) vec.merge(t, w, Double::sum);
        });
        v.followedTopics().forEach(t -> vec.merge(t, 1.0, Double::sum));
        v.sessionInterest().forEach((t, w) -> { if (w > 0) vec.merge(t, 3.0 * w, Double::sum); });
        return vec;
    }

    // ── 2. followed creators ─────────────────────────────────────────────────

    List<UUID> followed(Viewer v, int quota) {
        if (quota <= 0) return List.of();
        List<UUID> ids = new ArrayList<>();
        for (PostByAuthorEntity e : reelFeed.followingReels(v.id(), quota, null)) ids.add(e.getPostId());
        return ids;
    }

    // ── 3. social ────────────────────────────────────────────────────────────

    List<UUID> social(Viewer v, int quota) {
        if (quota <= 0) return List.of();
        List<UUID> actors = relationships.topActors(v.graph(), props.getSocial().getTopActorsK());
        if (actors.isEmpty()) return List.of();
        Instant since = Instant.now().minus(props.getSocial().getWindowHoursGeneral(), ChronoUnit.HOURS);
        LinkedHashSet<UUID> ids = new LinkedHashSet<>();
        for (ActivityRow r : activity.recentByActors(actors, since, null, quota * 3)) {
            if (!"POST".equalsIgnoreCase(r.entityType())) continue;
            ids.add(r.postId());
            if (ids.size() >= quota * 2) break;
        }
        return new ArrayList<>(ids);   // reels only after catalog filtering; privacy in SocialContextService
    }

    // ── 4. item-to-item ──────────────────────────────────────────────────────

    List<UUID> itemItem(Viewer v, int quota, Retrieved acc) {
        if (quota <= 0) return List.of();
        List<UUID> positives = store.positiveReels(v.id(), 15);
        if (positives.isEmpty()) return List.of();
        Map<UUID, ReelMeta> seeds = catalog.load(positives);
        Set<Integer> seedTopics = new HashSet<>();
        Set<UUID> seedCreators = new HashSet<>();
        seeds.values().forEach(m -> { if (m.topicId() != null) seedTopics.add(m.topicId()); seedCreators.add(m.creatorId()); });
        List<ReelsByDayEntity> pool = pool();
        Map<UUID, ReelMeta> metas = load(acc, pool.stream().map(ReelsByDayEntity::getPostId).toList());
        List<Map.Entry<UUID, Double>> scored = new ArrayList<>();
        for (ReelsByDayEntity e : pool) {
            if (positives.contains(e.getPostId())) continue;
            ReelMeta m = metas.get(e.getPostId());
            if (m == null) continue;
            double s = (m.topicId() != null && seedTopics.contains(m.topicId()) ? 1.0 : 0)
                     + (seedCreators.contains(m.creatorId()) ? 1.0 : 0);
            if (s > 0) scored.add(Map.entry(m.id(), s));
        }
        scored.sort(Map.Entry.<UUID, Double>comparingByValue().reversed());
        return top(scored, quota);
    }

    // ── 5. topic / interest ──────────────────────────────────────────────────

    List<UUID> topic(Viewer v, int quota, Retrieved acc) {
        if (quota <= 0) return List.of();
        LinkedHashSet<Integer> ts = new LinkedHashSet<>(v.followedTopics());
        ts.addAll(topics.topTopics(v.id(), 8));
        v.sessionInterest().entrySet().stream().filter(e -> e.getValue() > 0.2).forEach(e -> ts.add(e.getKey()));
        if (ts.isEmpty()) return List.of();
        List<UUID> ids = topicIndex.page(ts, null, quota * 3).stream().map(PostTopicIndex.Entry::postId).toList();
        Map<UUID, ReelMeta> metas = load(acc, ids);                      // keeps only REEL posts
        List<UUID> out = new ArrayList<>();
        for (UUID id : ids) if (metas.containsKey(id)) out.add(id);
        return out.size() > quota ? out.subList(0, quota) : out;
    }

    // ── 6. trending ──────────────────────────────────────────────────────────

    List<UUID> trending(Viewer v, int quota, Retrieved acc) {
        if (quota <= 0) return List.of();
        List<ReelsByDayEntity> ranked = reelFeed.forYouReels(v.id(), quota * 2);
        Map<UUID, ReelMeta> metas = load(acc, ranked.stream().map(ReelsByDayEntity::getPostId).toList());
        List<UUID> match = new ArrayList<>(), other = new ArrayList<>();
        for (ReelsByDayEntity e : ranked) {                              // language-aware: the viewer's language first
            ReelMeta m = metas.get(e.getPostId());
            if (m == null) continue;
            (languageMatches(v.language(), m.language()) ? match : other).add(e.getPostId());
        }
        match.addAll(other);
        return match.size() > quota ? match.subList(0, quota) : match;
    }

    // ── 7. exploration ───────────────────────────────────────────────────────

    List<UUID> exploration(Viewer v, int quota) {
        if (quota <= 0) return List.of();
        List<UUID> ids = new ArrayList<>();
        for (ReelStore.PoolRow p : store.explorationPool(quota * 2, props.getReels().getCreatorDailyTestSlots())) {
            ids.add(p.reelId());
            if (ids.size() >= quota) break;
        }
        return ids;
    }

    // ── shared helpers ───────────────────────────────────────────────────────

    /** Recent Reels of the last few UTC day buckets, cached for a few seconds (shared by three sources). */
    List<ReelsByDayEntity> pool() {
        long now = System.currentTimeMillis();
        if (now - poolLoadedAt < POOL_TTL_MS && !poolCache.isEmpty()) return poolCache;
        FeedProperties.Reels r = props.getReels();
        List<ReelsByDayEntity> all = new ArrayList<>();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        int perDay = Math.max(50, r.getRetrievalMax() / 4);
        for (int d = 0; d < 14 && all.size() < r.getRetrievalMax(); d++) {
            try { all.addAll(reelsByDay.firstPage(today.minusDays(d).toString(), perDay)); }
            catch (Exception e) { log.debug("[REELS] day bucket unavailable: {}", e.getMessage()); }
        }
        poolCache = all;
        poolLoadedAt = now;
        return all;
    }

    private Map<UUID, ReelMeta> load(Retrieved acc, Collection<UUID> ids) {
        List<UUID> missing = ids.stream().filter(i -> !acc.metas().containsKey(i)).toList();
        if (!missing.isEmpty()) acc.metas().putAll(catalog.load(missing));
        Map<UUID, ReelMeta> out = new HashMap<>();
        for (UUID id : ids) { ReelMeta m = acc.metas().get(id); if (m != null) out.put(id, m); }
        return out;
    }

    private static List<UUID> top(List<Map.Entry<UUID, Double>> scored, int quota) {
        List<UUID> out = new ArrayList<>(Math.min(quota, scored.size()));
        for (int i = 0; i < Math.min(quota, scored.size()); i++) out.add(scored.get(i).getKey());
        return out;
    }

    /** Same language, or either side unknown; the two Kurdish varieties count as the viewer's {@code ku}. */
    public static boolean languageMatches(String viewer, String reel) {
        if (viewer == null || reel == null) return true;
        if (viewer.equalsIgnoreCase(reel)) return true;
        String v = viewer.toLowerCase(Locale.ROOT);
        return (v.startsWith("ku") || v.equals("ckb") || v.equals("kmr")) && (reel.equals("ckb") || reel.equals("kmr"));
    }
}
