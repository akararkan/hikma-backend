package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.ReelModels.*;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.core.SocialModels.StoryDecision;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.ReelRetrieval.Retrieved;
import ak.dev.nibras.app.feed.reels.ReelRetrieval.Viewer;
import ak.dev.nibras.app.feed.reels.ReelSessionStore.NextBatch;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.PostFacts;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.social.SocialContextService.PostRef;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.knowledge.topics.TopicFollowStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.cassandra.service.ReelFeedService;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The Reels pipeline (spec §14.2). A separate pipeline from the post feed, sharing identity, eligibility and
 * event infrastructure with it:
 *
 * <pre>
 *  1 retrieval (≤1,500)  →  2 eligibility  →  3 pre-rank (300)  →  4 full rank (50)
 *  →  5 sequence / diversity / friend + exploration slots  →  6 serve batch + prefetch hints
 *  →  7 log events (async, {@link ReelEventService})  →  8 real-time session-embedding update
 * </pre>
 *
 * <ul>
 *   <li><b>Eligibility is a hard gate</b> — {@link EligibilityService} (blocks, mutes, audience, account state,
 *       hidden things) plus the Reels-specific gates: the Reel must be PUBLISHED, must have passed the safety
 *       stage, must not be held in its test pool, and must be admitted to this viewer by its stage
 *       ({@link TestPoolPolicy#admits}). It is re-run on a cached batch before it is served.</li>
 *   <li><b>Social context</b> uses the same privacy path as posts ({@link SocialContextService}); a friend only
 *       <i>watching</i> a Reel is never stored, so never shown.</li>
 *   <li><b>No filler</b> — when the sequencer runs out of rule-abiding, above-floor Reels the response is empty with
 *       {@code allCaughtUp = true} (§14.10).</li>
 *   <li><b>Next-batch cache</b> — after serving, the next batch is computed off-thread and cached; it is used only
 *       if fewer than three strong signals arrived meanwhile (a skimming viewer), otherwise a fresh, adapted batch
 *       is built — real-time adaptation wins over latency.</li>
 * </ul>
 * Per-stage timers are published as {@code feed.reels.stage{stage=…}} (budget p95 ≤ 250 ms total).
 *
 * <p><b>Known limits:</b> no date of birth exists in the schema, so the stricter "minor" wellbeing defaults are never
 * triggered; auto-generated captions are not stored, so {@code captionsAvailable} is empty.</p>
 */
@Slf4j
@Service
public class ReelEngineService implements ak.dev.nibras.app.feed.ranking.ReelsCarouselProvider {

    private static final List<Source> LABEL_PRIORITY = List.of(Source.FOLLOWED, Source.SOCIAL, Source.EMBEDDING,
            Source.TOPIC, Source.ITEM_ITEM, Source.TRENDING, Source.EXPLORATION);
    private static final int CACHE_MAX_STRONG_SIGNALS = 2;

    private final FeedProperties props;
    private final ReelRetrieval retrieval;
    private final ReelCatalog catalog;
    private final ReelStore store;
    private final ReelSessionStore sessions;
    private final EligibilityService eligibility;
    private final RelationshipService relationships;
    private final SocialContextService socialContext;
    private final TopicScoreStore topicScores;
    private final TopicFollowStore topicFollows;
    private final AuthorAffinityService affinity;
    private final PostCounterRepository counters;
    private final PostHydrator hydrator;
    private final ProfileLookup profiles;
    private final ReelFeedService reelFeed;
    private final SocialActivityStore activity;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final MeterRegistry meters;

    public ReelEngineService(FeedProperties props, ReelRetrieval retrieval, ReelCatalog catalog, ReelStore store,
                             ReelSessionStore sessions, EligibilityService eligibility, RelationshipService relationships,
                             SocialContextService socialContext, TopicScoreStore topicScores, TopicFollowStore topicFollows,
                             AuthorAffinityService affinity, PostCounterRepository counters, PostHydrator hydrator,
                             ProfileLookup profiles, ReelFeedService reelFeed, SocialActivityStore activity,
                             ThreadPoolTaskExecutor taskExecutor, MeterRegistry meters) {
        this.props = props; this.retrieval = retrieval; this.catalog = catalog; this.store = store;
        this.sessions = sessions; this.eligibility = eligibility; this.relationships = relationships;
        this.socialContext = socialContext; this.topicScores = topicScores; this.topicFollows = topicFollows;
        this.affinity = affinity; this.counters = counters; this.hydrator = hydrator; this.profiles = profiles;
        this.reelFeed = reelFeed; this.activity = activity; this.taskExecutor = taskExecutor; this.meters = meters;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Public API
    // ═════════════════════════════════════════════════════════════════════════

    /** One batch of the full-screen Reels feed. */
    public BatchResponse feed(UUID viewer, String sessionIdIn, Integer batchSize, String cursor) {
        long t0 = System.nanoTime();
        FeedProperties.Reels cfg = props.getReels();
        String sessionId = sessionIdIn == null || sessionIdIn.isBlank() ? UUID.randomUUID().toString() : sessionIdIn;
        int n = Math.max(1, Math.min(batchSize == null ? cfg.getBatchSize() : batchSize, 12));
        String batchId = "rb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);

        Ctx ctx = timed("context", () -> context(viewer, sessionId));
        List<UUID> ids = List.of();
        Map<UUID, List<String>> reasons = new HashMap<>();
        List<UUID> prefetch = List.of();
        boolean cached = false;

        if (sessionIdIn != null && !sessionIdIn.isBlank()) {
            Optional<NextBatch> nb = sessions.takeNext(viewer, sessionId);
            if (nb.isPresent()) {
                Served s = timed("cached-revalidate", () -> serveCached(ctx, sessionId, nb.get()));
                if (s != null) { ids = s.ids(); reasons = s.reasons(); cached = true; }
            }
        }
        if (!cached) {
            ReelSession seq = sessions.loadSeq(viewer, sessionId);
            Batch b = computeBatch(ctx, seq, n, true);
            sessions.saveSeq(viewer, sessionId, seq);
            ids = b.items().stream().map(ReelCandidate::reelId).toList();
            reasons = b.reasons();
            prefetch = b.remainder().stream().map(r -> r.reel().reelId()).limit(cfg.getPrefetch()).toList();
        }

        final List<UUID> servedIds = ids;
        final Map<UUID, List<String>> servedReasons = reasons;
        List<ReelCard> cards = timed("cards", () -> cards(ctx, servedIds, servedReasons));
        boolean caughtUp = cards.isEmpty();
        ReelDtos.Wellbeing wb = wellbeing(viewer);
        if (!caughtUp) scheduleNext(viewer, sessionId, n);

        long took = (System.nanoTime() - t0) / 1_000_000;
        meters.timer("feed.reels.batch", "cached", String.valueOf(cached)).record(java.time.Duration.ofMillis(took));
        if (caughtUp) meters.counter("feed.reels.caught_up").increment();
        return new BatchResponse(batchId, sessionId, cards, prefetch,
                caughtUp ? null : Cursors.encode("rc", Instant.now()), caughtUp, wb, cached, took);
    }

    /**
     * 3–5 eligible, ranked, privacy-safe Reels for the For You "Reels unit" (§16). Side-effect free: it does not
     * touch the persisted Reels session, so scrolling the post feed never consumes the Reels tab's sequencing state.
     */
    public List<ReelCard> carousel(UUID viewer, int count) {
        int n = Math.max(1, Math.min(count, props.getMix().getReelsUnitMax()));
        try {
            Ctx ctx = context(viewer, "carousel");
            Batch b = computeBatch(ctx, new ReelSession(), n, false);
            return cards(ctx, b.items().stream().map(ReelCandidate::reelId).toList(), b.reasons());
        } catch (Exception e) {
            log.debug("[REELS] carousel unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    /** The "Friends' Reels" row: Reels created or shared by followed accounts and mutual friends, newest first (§14.8). */
    public FriendsResponse friends(UUID viewer, String cursor, int limit) {
        int n = Math.max(1, Math.min(limit, 30));
        Instant before = Cursors.decode("rc", cursor);
        Ctx ctx = context(viewer, "friends");
        Map<UUID, Instant> when = new LinkedHashMap<>();
        try {
            for (PostByAuthorEntity e : reelFeed.followingReels(viewer, n * 2, before)) when.put(e.getPostId(), e.getCreatedAt());
        } catch (Exception e) { log.debug("[REELS] friends/created unavailable: {}", e.getMessage()); }
        try {   // reels shared by the people the viewer follows (privacy applied below by assemble/eligibility)
            List<UUID> actors = relationships.topActors(ctx.v().graph(), props.getSocial().getTopActorsK());
            for (ActivityRow r : activity.recentByActors(actors, Instant.now().minus(7, ChronoUnit.DAYS), before, n * 4)) {
                if (r.action() == ActionType.SHARE) when.merge(r.postId(), r.createdAt(), (a, b) -> a.isAfter(b) ? a : b);
            }
        } catch (Exception e) { log.debug("[REELS] friends/shared unavailable: {}", e.getMessage()); }

        Map<UUID, ReelMeta> metas = catalog.load(when.keySet());
        List<UUID> ok = eligibleIds(ctx, metas.values()).stream()
                .sorted(Comparator.comparing((UUID id) -> when.get(id)).reversed()).limit(n).toList();
        Map<UUID, List<String>> reasons = new HashMap<>();
        ok.forEach(id -> reasons.put(id, List.of("FRIENDS_REEL")));
        List<ReelCard> items = cards(ctx, ok, reasons);
        Instant oldest = ok.isEmpty() ? null : ok.stream().map(when::get).min(Comparator.naturalOrder()).orElse(null);
        return new FriendsResponse(items, oldest == null ? null : Cursors.encode("rc", oldest));
    }

    /**
     * The "Following" tab: Reels CREATED by accounts the viewer follows, newest first, through the same hard gate as
     * every other surface (blocks, mutes, privacy, hidden things, not-interested, held/unpublished).
     */
    public FriendsResponse following(UUID viewer, String cursor, int limit) {
        int n = Math.max(1, Math.min(limit, 30));
        Instant before = Cursors.decode("rc", cursor);
        Ctx ctx = context(viewer, "following");
        Map<UUID, Instant> when = new LinkedHashMap<>();
        try {
            // over-fetch: the gate drops hidden/blocked rows, so a page must still come out full when it can
            for (PostByAuthorEntity e : reelFeed.followingReels(viewer, n * 3, before)) when.put(e.getPostId(), e.getCreatedAt());
        } catch (Exception e) { log.debug("[REELS] following unavailable: {}", e.getMessage()); }
        return gatedPage(ctx, when, n, "FOLLOWED_AUTHOR");
    }

    /**
     * The "Latest" tab: every public Reel newest first (global, chronological), through the hard gate. Cursor paging:
     * the response's {@code nextCursor} is the createdAt of the oldest row read, so a page the gate empties still moves on.
     */
    public FriendsResponse latest(UUID viewer, String cursor, int limit) {
        int n = Math.max(1, Math.min(limit, 30));
        Instant before = Cursors.decode("rc", cursor);
        Ctx ctx = context(viewer, "latest");
        Map<UUID, Instant> when = new LinkedHashMap<>();
        Instant oldestRead = null;
        try {
            for (var r : reelFeed.latestReels(before, n * 3)) {
                when.put(r.getPostId(), r.getCreatedAt());
                if (r.getCreatedAt() != null && (oldestRead == null || r.getCreatedAt().isBefore(oldestRead))) oldestRead = r.getCreatedAt();
            }
        } catch (Exception e) { log.debug("[REELS] latest unavailable: {}", e.getMessage()); }
        FriendsResponse page = gatedPage(ctx, when, n, "NEW_CONTENT");
        // when the gate emptied the whole read window but older rows exist, keep the cursor moving
        if ((page.nextCursor() == null) && oldestRead != null && when.size() >= n * 3) {
            return new FriendsResponse(page.items(), Cursors.encode("rc", oldestRead));
        }
        return page;
    }

    private FriendsResponse gatedPage(Ctx ctx, Map<UUID, Instant> when, int n, String reasonCode) {
        Map<UUID, ReelMeta> metas = catalog.load(when.keySet());
        List<UUID> ok = eligibleIds(ctx, metas.values()).stream()
                .sorted(Comparator.comparing((UUID id) -> when.get(id)).reversed()).limit(n).toList();
        Map<UUID, List<String>> reasons = new HashMap<>();
        ok.forEach(id -> reasons.put(id, List.of(reasonCode)));
        List<ReelCard> items = cards(ctx, ok, reasons);
        Instant oldest = ok.isEmpty() ? null : ok.stream().map(when::get).min(Comparator.naturalOrder()).orElse(null);
        return new FriendsResponse(items, oldest == null ? null : Cursors.encode("rc", oldest));
    }

    public void endSession(UUID viewer, String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) sessions.end(viewer, sessionId);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Pipeline
    // ═════════════════════════════════════════════════════════════════════════

    record Ctx(Viewer v, ViewerFilter filter, Set<UUID> watched, Instant now) { }

    record Batch(List<ReelCandidate> items, Map<UUID, List<String>> reasons, List<RankedReel> remainder,
                 Map<UUID, StoryDecision> decisions) { }

    private record Served(List<UUID> ids, Map<UUID, List<String>> reasons) { }

    Ctx context(UUID viewer, String sessionId) {
        Graph g = relationships.graphOf(viewer);
        ViewerFilter filter = eligibility.filterFor(viewer);
        Map<Integer, TopicScoreStore.Score> scores = safeMap(() -> topicScores.of(viewer));
        Set<Integer> followedTopics = new HashSet<>();
        try { followedTopics.addAll(topicFollows.followedSet(viewer)); } catch (Exception ignored) { /* optional */ }
        Map<Integer, Double> session = sessions.interest(viewer, sessionId);
        ProfileLookup.Profile me = null;
        try { me = profiles.one(viewer); } catch (Exception ignored) { /* optional */ }
        boolean cold = false;
        try { cold = store.viewCount(viewer) < props.getReels().getColdStartReels(); } catch (Exception ignored) { /* optional */ }
        Set<UUID> watched = new HashSet<>();
        try { watched = store.recentlyWatched(viewer, props.getReels().getSeenRetentionDays()); } catch (Exception ignored) { /* optional */ }
        return new Ctx(new Viewer(viewer, g, scores, followedTopics, session, me == null ? null : me.language(), cold),
                filter, watched, Instant.now());
    }

    private <K, V> Map<K, V> safeMap(Supplier<Map<K, V>> s) {
        try { return s.get(); } catch (Exception e) { return new HashMap<>(); }
    }

    /** Steps 1–5: retrieve, gate, rank, sequence. Mutates {@code seq} (what was just served). */
    Batch computeBatch(Ctx ctx, ReelSession seq, int n, boolean allowFillerFloor) {
        FeedProperties.Reels cfg = props.getReels();
        Retrieved r = timed("retrieval", () -> retrieval.retrieve(ctx.v()));
        Set<UUID> candidateIds = r.sources().keySet();
        List<UUID> missing = candidateIds.stream().filter(i -> !r.metas().containsKey(i)).toList();
        if (!missing.isEmpty()) r.metas().putAll(catalog.load(missing));

        // 2. eligibility — the hard gate, then stage admission
        List<Eligible> eligible = timed("eligibility", () -> gate(ctx, r));
        if (eligible.isEmpty()) return new Batch(List.of(), Map.of(), List.of(), Map.of());

        // social context for every eligible candidate (same privacy path as posts)
        List<PostRef> refs = eligible.stream().map(e -> new PostRef(e.meta().id(), e.meta().creatorId(), "POST",
                ContentClass.REEL, true, e.meta().createdAt())).toList();
        Map<UUID, StoryDecision> decisions = timed("social", () ->
                socialContext.assemble(ctx.v().graph(), ctx.filter(), refs, ctx.now()));

        // features
        List<ReelCandidate> cands = timed("features", () -> features(ctx, eligible, r.sources(), decisions));

        // 3. pre-rank (cheap), 4. full rank
        List<ReelCandidate> pre = timed("pre-rank", () -> preRank(cands, ctx.now(), cfg.getPreRankKeep()));
        List<RankedReel> ranked = timed("rank", () -> fullRank(pre, ctx.now(), cfg.getFullRankKeep()));

        // 5. sequencing
        List<ReelCandidate> picked = timed("sequence", () -> ReelSequencer.sequence(ranked, n, seq, cfg, ctx.watched(),
                allowFillerFloor ? cfg.getFillerFloor() : Double.NEGATIVE_INFINITY));

        Set<UUID> pickedIds = picked.stream().map(ReelCandidate::reelId).collect(Collectors.toSet());
        Map<UUID, List<String>> reasons = new HashMap<>();
        for (ReelCandidate c : picked) reasons.put(c.reelId(), reasonCodes(c, r.sources().get(c.reelId()), decisions.get(c.reelId())));
        List<RankedReel> rest = ranked.stream().filter(x -> !pickedIds.contains(x.reel().reelId())
                && !ctx.watched().contains(x.reel().reelId())).toList();
        return new Batch(picked, reasons, rest, decisions);
    }

    private record Eligible(ReelMeta meta, ReelStore.PoolRow pool, int stage) { }

    /** Hard gate + Reels-specific gates (PUBLISHED, safety passed, not held, admitted by stage). */
    private List<Eligible> gate(Ctx ctx, Retrieved r) {
        List<ReelMeta> metas = r.sources().keySet().stream().map(r.metas()::get).filter(Objects::nonNull)
                .filter(m -> !ctx.v().id().equals(m.creatorId())).toList();
        Set<UUID> ok = eligibleIds(ctx, metas);
        Map<UUID, ReelStore.PoolRow> pools = safeMap(() -> store.pools(ok));
        List<Eligible> out = new ArrayList<>(ok.size());
        for (ReelMeta m : metas) {
            if (!ok.contains(m.id())) continue;
            ReelStore.PoolRow pool = pools.get(m.id());
            if (pool != null && pool.held()) continue;
            int stage = effectiveStage(m, pool, ctx.now());
            double topicRel = topicRelevance(ctx, m.topicId());
            boolean follower = ctx.v().graph().follows(m.creatorId());
            boolean langMatch = ReelRetrieval.languageMatches(ctx.v().language(), m.language());
            long imps = pool == null ? 0 : pool.impressions();
            if (!TestPoolPolicy.admits(stage, topicRel >= 0.3, langMatch, follower, imps,
                    stableRoll(ctx.v().id(), m.id()), props.getReels())) continue;
            out.add(new Eligible(m, pool, stage));
        }
        return out;
    }

    /** {@link EligibilityService} over Reels metas: PUBLISHED + audience + blocks/mutes + account state + hidden things. */
    private Set<UUID> eligibleIds(Ctx ctx, Collection<ReelMeta> metas) {
        List<PostFacts> facts = metas.stream().map(m -> new PostFacts(m.id(), m.creatorId(), m.status(),
                m.visibility(), m.topicId(), "POST")).toList();
        return eligibility.eligiblePosts(ctx.filter(), facts, ctx.v().graph().following(), null);
    }

    /**
     * A Reel without a pool row is either pre-feature content (older than a day → grandfathered at BROAD) or brand
     * new and waiting for the next enrolment sweep (stage 0: not served, except it is never lost).
     */
    static int effectiveStage(ReelMeta m, ReelStore.PoolRow pool, Instant now) {
        if (pool != null) return pool.stage();
        if (m.createdAt() != null && m.createdAt().isBefore(now.minus(1, ChronoUnit.DAYS))) return TestPoolPolicy.BROAD;
        return TestPoolPolicy.SAFETY;
    }

    /** Deterministic per (viewer, reel): a Reel does not flap in and out of a viewer's seed audience between requests. */
    static double stableRoll(UUID viewer, UUID reel) {
        long h = viewer.getMostSignificantBits() * 31 + viewer.getLeastSignificantBits()
                + 17 * reel.getMostSignificantBits() + 13 * reel.getLeastSignificantBits();
        h ^= (h >>> 33); h *= 0xff51afd7ed558ccdL; h ^= (h >>> 33);
        return (Math.floorMod(h, 10_000L)) / 10_000.0;
    }

    private double topicRelevance(Ctx ctx, Integer topicId) {
        if (topicId == null) return 0;
        TopicScoreStore.Score s = ctx.v().topicScores().getOrDefault(topicId, TopicScoreStore.Score.ZERO);
        double learned = ValueModel.topicRelevance(s.longTerm(), s.shortTerm(), ctx.v().followedTopics().contains(topicId), false);
        return Math.max(learned, SessionInterest.relevance(ctx.v().sessionInterest(), topicId));
    }

    private List<ReelCandidate> features(Ctx ctx, List<Eligible> eligible, Map<UUID, EnumSet<Source>> sources,
                                         Map<UUID, StoryDecision> decisions) {
        List<UUID> ids = eligible.stream().map(e -> e.meta().id()).toList();
        Map<UUID, PostCounterEntity> counts = new HashMap<>();
        try { counters.findAllByPostIdIn(ids).forEach(c -> counts.put(c.getPostId(), c)); } catch (Exception e) { log.debug("[REELS] counters unavailable"); }
        Map<UUID, ReelStore.ViewAgg> aggs = safeMap(() -> store.viewAggregates(ids));
        Set<UUID> creators = eligible.stream().map(e -> e.meta().creatorId()).collect(Collectors.toSet());
        Map<UUID, Long> aff = affinity.bulkFor(ctx.v().id(), creators);

        List<ReelCandidate> out = new ArrayList<>(eligible.size());
        for (Eligible e : eligible) {
            ReelMeta m = e.meta();
            StoryDecision d = decisions.get(m.id());
            EnumSet<Source> srcs = EnumSet.copyOf(sources.getOrDefault(m.id(), EnumSet.of(Source.TRENDING)));
            if (d == null) srcs.remove(Source.SOCIAL);                     // proposed for friend activity that did not survive privacy
            if (srcs.isEmpty()) continue;
            Source label = LABEL_PRIORITY.stream().filter(srcs::contains).findFirst().orElse(Source.TRENDING);

            ReelStore.PoolRow p = e.pool();
            PostCounterEntity c = counts.get(m.id());
            ReelStore.ViewAgg a = aggs.get(m.id());
            ReelStats stats = new ReelStats(p == null ? 0 : p.impressions(), p == null ? 0 : p.qualifiedViews(),
                    a == null ? 0 : a.watchRatioSum(), p == null ? 0 : p.completions(), a == null ? 0 : a.replays(),
                    p == null ? 0 : p.fastSkips(), n(c == null ? null : c.getReactionCount()),
                    n(c == null ? null : c.getCommentCount()), n(c == null ? null : c.getShareCount()),
                    n(c == null ? null : c.getSaveCount()), p == null ? 0 : p.follows(),
                    p == null ? 0 : p.hides(), p == null ? 0 : p.reports());
            double reportRate = stats.qualifiedImpressions() < 30 ? 0 : (double) stats.reports() / stats.qualifiedImpressions();
            List<UUID> friendActors = d == null ? List.of() : d.headlineActors().stream().map(Actor::id).toList();
            out.add(new ReelCandidate(m.id(), m.creatorId(), m.topicId(), m.language(), m.durationMs(), m.createdAt(),
                    label, e.stage(), stats, ctx.v().graph().follows(m.creatorId()), topicRelevance(ctx, m.topicId()),
                    ValueModel.creatorAffinity(aff.getOrDefault(m.creatorId(), 0L)),
                    d == null ? 0 : d.socialBoost(), friendActors, d == null ? 0 : d.totalActorCount(),
                    Math.min(1.0, reportRate * 20), m.dupKey(), m.clusterKey(),
                    e.stage() >= TestPoolPolicy.SEED && e.stage() <= TestPoolPolicy.EXPAND
                            && !ctx.v().graph().follows(m.creatorId())));
        }
        return out;
    }

    /** Cheap score used only to cut ~1,500 → ~300 before the full ranker (§14.2 step 3). */
    static List<ReelCandidate> preRank(List<ReelCandidate> in, Instant now, int keep) {
        List<Map.Entry<ReelCandidate, Double>> scored = new ArrayList<>(in.size());
        for (ReelCandidate c : in) {
            double s = 0.6 * c.topicRel() + 0.8 * c.socialBoost() + (c.viewerFollowsCreator() ? 0.3 : 0)
                    + 0.3 * Math.max(0, c.creatorAffinity())
                    + 0.3 * FeedMath.freshness(FeedMath.ageHours(c.createdAt(), now), 60)
                    + (c.source() == Source.EXPLORATION ? 0.15 : 0) - 2.0 * c.qualityRisk();
            scored.add(Map.entry(c, s));
        }
        scored.sort(Map.Entry.<ReelCandidate, Double>comparingByValue().reversed());
        return scored.stream().limit(keep).map(Map.Entry::getKey).toList();
    }

    private List<RankedReel> fullRank(List<ReelCandidate> in, Instant now, int keep) {
        Map<String, ReelRanker.Baseline> baselines = new HashMap<>();
        List<RankedReel> out = new ArrayList<>(in.size());
        for (ReelCandidate c : in) {
            String bucket = FeedMath.durationBucket(c.durationMs(), props.getReels().getDurationBucketsSec());
            String key = bucket + "|" + c.language() + "|" + c.topicId();
            ReelRanker.Baseline base = baselines.computeIfAbsent(key, k -> {
                try { return store.cohortBaseline(bucket, c.language(), c.topicId()); }
                catch (Exception e) { return ReelRanker.Baseline.defaults(props.getReels()); }
            });
            out.add(new RankedReel(c, ReelRanker.value(c, base, props, now)));
        }
        out.sort(Comparator.comparingDouble(RankedReel::value).reversed());
        return out.size() > keep ? new ArrayList<>(out.subList(0, keep)) : out;
    }

    // ── cached next batch ────────────────────────────────────────────────────

    private void scheduleNext(UUID viewer, String sessionId, int n) {
        try {
            taskExecutor.execute(() -> {
                try {
                    Ctx ctx = context(viewer, sessionId);
                    ReelSession seq = sessions.loadSeq(viewer, sessionId);
                    Batch b = computeBatch(ctx, seq, n, true);
                    if (b.items().isEmpty()) return;
                    NextBatch nb = new NextBatch();
                    b.items().forEach(c -> nb.ids.add(c.reelId().toString()));
                    b.reasons().forEach((k, v) -> nb.reasons.put(k.toString(), v));
                    nb.seq = ReelSessionStore.snapshot(seq);
                    nb.strongAtCompute = sessions.counter(viewer, sessionId, "strong");
                    nb.computedAt = System.currentTimeMillis();
                    sessions.cacheNext(viewer, sessionId, nb);
                } catch (Exception e) {
                    log.debug("[REELS] next-batch precompute skipped: {}", e.getMessage());
                }
            });
        } catch (Exception e) {
            log.debug("[REELS] executor rejected precompute: {}", e.getMessage());
        }
    }

    /**
     * Serve the cached batch only if nothing material changed AND it still passes the hard gate. Returns null when
     * the cache cannot be used (the caller computes a fresh, adapted batch).
     */
    private Served serveCached(Ctx ctx, String sessionId, NextBatch nb) {
        long strongNow = sessions.counter(ctx.v().id(), sessionId, "strong");
        if (strongNow - nb.strongAtCompute > CACHE_MAX_STRONG_SIGNALS) return null;
        List<UUID> ids = nb.ids.stream().map(UUID::fromString).toList();
        Map<UUID, ReelMeta> metas = catalog.load(ids);
        Set<UUID> ok = eligibleIds(ctx, metas.values());                 // ALWAYS re-check at delivery (§6)
        Map<UUID, ReelStore.PoolRow> pools = safeMap(() -> store.pools(ok));
        List<UUID> keep = new ArrayList<>();
        for (UUID id : ids) {
            ReelStore.PoolRow p = pools.get(id);
            if (ok.contains(id) && !(p != null && p.held()) && !ctx.watched().contains(id)) keep.add(id);
        }
        if (keep.size() * 2 < ids.size() || keep.isEmpty()) return null;
        if (nb.seq != null) {
            ReelSession adopted = new ReelSession();
            ReelSessionStore.apply(nb.seq, adopted);
            sessions.saveSeq(ctx.v().id(), sessionId, adopted);
        }
        Map<UUID, List<String>> reasons = new HashMap<>();
        for (UUID id : keep) reasons.put(id, nb.reasons.getOrDefault(id.toString(), List.of("CACHED_BATCH")));
        return new Served(keep, reasons);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Cards
    // ═════════════════════════════════════════════════════════════════════════

    /** Hydrate to §24.2 cards, preserving the sequenced order. Runs on the request thread (viewer flags via security context). */
    List<ReelCard> cards(Ctx ctx, List<UUID> ids, Map<UUID, List<String>> reasons) {
        if (ids.isEmpty()) return List.of();
        Map<UUID, FeedItemResponse> items = new HashMap<>();
        for (FeedItemResponse i : hydrator.hydrateByIds(ids)) items.put(i.id(), i);
        Map<UUID, ReelMeta> metas = catalog.load(ids);
        List<PostRef> refs = ids.stream().map(metas::get).filter(Objects::nonNull)
                .map(m -> new PostRef(m.id(), m.creatorId(), "POST", ContentClass.REEL, true, m.createdAt())).toList();
        Map<UUID, StoryDecision> decisions = socialContext.assemble(ctx.v().graph(), ctx.filter(), refs, ctx.now());

        List<ReelCard> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            FeedItemResponse it = items.get(id);
            ReelMeta m = metas.get(id);
            if (it == null || m == null) continue;                       // vanished between ranking and delivery
            var a = it.author();
            Creator creator = new Creator(it.authorId(), a == null ? null : a.fullName(),
                    a == null ? null : a.profileImage(), ctx.v().graph().follows(it.authorId()));
            Video video = new Video(it.videoHlsUrl(), it.videoUrl(),
                    m.durationKnown() ? m.durationMs() : 0L, it.mediaUrl());
            StoryDecision d = decisions.get(id);
            SocialContext social = d == null ? null : socialOf(d);
            List<String> rs = new ArrayList<>(reasons.getOrDefault(id, List.of()));
            if (d != null && !rs.contains(d.contextType().name())) rs.add(d.contextType().name());
            out.add(new ReelCard(id, creator, video, List.of(), m.language(), it.textPreview(),
                    new Counts(it.reactionCount(), it.commentCount(), it.shareCount()),
                    it.likedByMe(), it.savedByMe(), social, rs, it.createdAt()));
        }
        ak.dev.nibras.app.feed.reels.viewer.ReelItemEnricher e = viewerEnricher;
        return e == null ? out : e.enrich(ctx.v().id(), ctx.v().graph().following(), ctx.filter(), out);
    }

    /** Reels viewer enrichment (docs/feed/REELS_VIEWER.md); optional so the engine stays usable without it. */
    private ak.dev.nibras.app.feed.reels.viewer.ReelItemEnricher viewerEnricher;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setViewerEnricher(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.feed.reels.viewer.ReelItemEnricher e) {
        this.viewerEnricher = e;
    }

    /**
     * One reel for a deep link or the viewer's own reel (spec §11 #29). The same hard gate as the feed: absent when
     * deleted, held, blocked, private to others, or out of the viewer's audience. The creator always gets their own
     * reel (with its status), whatever its state, unless it is deleted.
     */
    public Optional<ReelCard> single(UUID viewer, UUID reelId) {
        Ctx ctx = context(viewer, "single-" + reelId);
        Map<UUID, ReelMeta> metas = catalog.load(List.of(reelId));
        ReelMeta m = metas.get(reelId);
        if (m == null || "DELETED".equalsIgnoreCase(m.status())) return Optional.empty();
        boolean own = viewer != null && viewer.equals(m.creatorId());
        if (!own) {
            if (!eligibleIds(ctx, metas.values()).contains(reelId)) return Optional.empty();
            ReelStore.PoolRow pool = safeMap(() -> store.pools(List.of(reelId))).get(reelId);
            if (pool != null && pool.held()) return Optional.empty();
        }
        List<ReelCard> cards = own ? ownCards(ctx, reelId) : cards(ctx, List.of(reelId), Map.of());
        return cards.isEmpty() ? Optional.empty() : Optional.of(cards.get(0));
    }

    /** The creator's own reel, even before it is published (PostHydrator hides non-public posts from everyone). */
    private List<ReelCard> ownCards(Ctx ctx, UUID reelId) {
        List<ReelCard> viaFeed = cards(ctx, List.of(reelId), Map.of());
        if (!viaFeed.isEmpty()) return viaFeed;
        Map<UUID, ReelMeta> metas = catalog.load(List.of(reelId));
        ReelMeta m = metas.get(reelId);
        if (m == null) return List.of();
        Creator creator = new Creator(m.creatorId(), null, null, false);
        ReelCard bare = new ReelCard(reelId, creator, new Video(null, null, m.durationKnown() ? m.durationMs() : 0L, null),
                List.of(), m.language(), m.text(), new Counts(0, 0, 0), false, false, null, List.of(), m.createdAt());
        ak.dev.nibras.app.feed.reels.viewer.ReelItemEnricher e = viewerEnricher;
        return e == null ? List.of(bare) : e.enrich(ctx.v().id(), ctx.v().graph().following(), ctx.filter(), List.of(bare));
    }

    /** The friend strip with the same privacy-filtered actors AND the same localized headline the post feed sends. */
    static SocialContext socialOf(StoryDecision d) {
        List<Person> people = d.headlineActors().stream().map(x -> new Person(x.id(), x.displayName(), x.avatarUrl())).toList();
        ak.dev.nibras.app.feed.api.FeedDtos.HeadlineDto headline = d.headlineActors().isEmpty() ? null
                : ak.dev.nibras.app.feed.ranking.FeedPipeline.headline(d, ak.dev.nibras.app.feed.core.StoryType.FRIEND_REEL_ACTIVITY);
        return new SocialContext(primary(d.primary()), people, d.totalActorCount(), headline);
    }

    static String primary(ActionType t) {
        return switch (t) {
            case LIKE -> "LIKED"; case REACTION -> "REACTED"; case COMMENT -> "COMMENTED";
            case REPLY -> "REPLIED"; case SHARE -> "SHARED"; case ANSWER -> "ANSWERED";
        };
    }

    static List<String> reasonCodes(ReelCandidate c, Set<Source> sources, StoryDecision d) {
        List<String> out = new ArrayList<>(3);
        Set<Source> s = sources == null ? Set.of(c.source()) : sources;
        for (Source src : LABEL_PRIORITY) {
            if (!s.contains(src) && src != c.source()) continue;
            out.add(switch (src) {
                case EMBEDDING -> "EMBEDDING_MATCH"; case FOLLOWED -> "FOLLOWED_CREATOR"; case SOCIAL -> "FRIEND_ACTIVITY";
                case ITEM_ITEM -> "SIMILAR_TO_WATCHED"; case TOPIC -> "TOPIC_MATCH"; case TRENDING -> "TRENDING";
                case EXPLORATION -> "NEW_CREATOR_TEST";
            });
            if (out.size() >= 2) break;
        }
        if (d != null) out.add(d.contextType().name());
        return out;
    }

    // ── wellbeing ────────────────────────────────────────────────────────────

    private ReelDtos.Wellbeing wellbeing(UUID viewer) {
        int minutes = 0;
        try { minutes = store.continuousMinutes(viewer); } catch (Exception ignored) { /* optional */ }
        int hour;
        try {
            ProfileLookup.Profile p = profiles.one(viewer);
            ZoneId zone = p != null && p.timezone() != null ? ZoneId.of(p.timezone()) : ZoneId.of("UTC");
            hour = ZonedDateTime.now(zone).getHour();
        } catch (Exception e) {
            hour = ZonedDateTime.now(ZoneId.of("UTC")).getHour();
        }
        var advice = ak.dev.nibras.app.feed.core.Wellbeing.evaluate(minutes, hour, false, props.getReels());
        return new ReelDtos.Wellbeing(advice.takeBreak(), advice.lateNight(), advice.suppressAutoplay(), advice.breakAfterMinutes(), minutes);
    }

    // ── utils ────────────────────────────────────────────────────────────────

    private static long n(Long v) { return v == null ? 0 : v; }

    private <T> T timed(String stage, Supplier<T> f) {
        Timer.Sample s = Timer.start(meters);
        try { return f.get(); } finally { s.stop(meters.timer("feed.reels.stage", "stage", stage)); }
    }
}
