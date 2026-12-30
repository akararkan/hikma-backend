package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.common.pagination.Keyset;
import ak.dev.nibras.app.feed.api.FeedDtos.*;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.*;
import ak.dev.nibras.app.feed.core.Candidate.Category;
import ak.dev.nibras.app.feed.core.FeedComposer.SessionState;
import ak.dev.nibras.app.feed.core.SocialModels.*;
import ak.dev.nibras.app.feed.core.ValueModel.Format;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.PostFacts;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.feed.social.RelationshipService.Graph;
import ak.dev.nibras.app.feed.social.SocialContextService;
import ak.dev.nibras.app.feed.social.SocialContextService.PostRef;
import ak.dev.nibras.app.feed.store.*;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.knowledge.topics.TopicFollowStore;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.post.cassandra.service.FeedTimelineService;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.cassandra.service.PostTopicIndex;
import ak.dev.nibras.app.post.dto.AuthorSummary;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.search.service.PostDiscoveryService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * The feed pipeline of spec §6, one implementation for every surface:
 *
 * <pre>
 * 1 candidate generation   followed timeline · friend activity · interests · discovery · trending · research · Q&A
 * 2 eligibility filtering  HARD gate: audience, blocks, mutes, hidden things, account + moderation state
 * 3 social-context assembly privacy-filtered friend activity → story type, headline, actors   (SocialContextService)
 * 4 feature construction   topic + creator relevance, smoothed engagement, freshness, quality risk, negatives
 * 5/6 prediction + ranking ValueModel (§12) incl. SocialBoost, with relevance floors for friend stories
 * 7 re-ranking             FeedComposer: slot budget, actor cap, author run, soft composition targets, dedupe
 * 8 delivery               featured comments, cursor, story log, session state
 * </pre>
 *
 * <p><b>Cursor contract.</b> Every source is windowed by time strictly below the cursor, so the cursor of a page
 * (its oldest consumed raw row) re-enters every source loss-free. Rows from the followed timeline are
 * <i>must-keep</i>: they ride on the page whatever their score, so a followed post is delivered exactly once, like the
 * legacy ranked feed — personalization decides the ORDER and what is added around them, not whether the people the
 * viewer follows are heard. Friend-activity, interest and discovery stories compete for the remaining slots.</p>
 */
@Slf4j
@Service
public class FeedPipeline {

    public enum Surface { FOR_YOU, FOLLOWING, FRIENDS, TRENDING, RESEARCH, QUESTIONS }

    /** @param top Following surface only: false = strict chronological (the default), true = ranked ("Top"). */
    /**
     * @param mediaOnly Trending only: keep posts that carry a picture or a video (Explore's grid). The pool is then
     *                  widened with the newest public photo posts and reels, so a young network whose recent posts are
     *                  mostly text still fills the grid with what it has.
     */
    public record Request(UUID viewer, Surface surface, String cursor, int limit, String sessionId,
                          boolean top, String scope, Integer scopeId, boolean mediaOnly) {
        /** Every caller but Explore's grid: stories with or without media. */
        public Request(UUID viewer, Surface surface, String cursor, int limit, String sessionId,
                       boolean top, String scope, Integer scopeId) {
            this(viewer, surface, cursor, limit, sessionId, top, scope, scopeId, false);
        }
    }

    /** Post types that carry a picture or a video: a photo post ({@code EMBEDDED} = text + media) and a reel. */
    private static final List<String> MEDIA_POST_TYPES = List.of("EMBEDDED", "REEL");
    /** How many of the newest photo posts / reels a media-only Trending request adds to its pool. */
    private static final int MEDIA_POOL = 150;

    private enum Src { FOLLOWED, SOCIAL, INTEREST, DISCOVERY, TRENDING, RESEARCH, QUESTION, LATEST }

    /** A post on its way through the pipeline. */
    private static final class Cand {
        final UUID id;
        FeedItemResponse item;
        PostByIdEntity post;                 // null for research / questions
        final EnumSet<Src> src = EnumSet.noneOf(Src.class);
        Instant storyTime;                   // the time that keys this candidate for the cursor
        boolean timelineRow;                 // came from the followed timeline → must keep
        Integer topicId;
        StoryDecision decision;
        Instant latestSocialAt;
        Candidate scored;
        ValueModel.Scored detail;
        Cand(UUID id) { this.id = id; }
    }

    private static final int SOCIAL_FETCH_FACTOR = 2;

    private final FeedProperties props;
    private final FeedTimelineService timeline;
    private final PostHydrator hydrator;
    private final PostByIdRepository postRepo;
    private final PostTopicIndex topicIndex;
    private final PostDiscoveryService discovery;
    private final TopicFollowStore topicFollows;
    private final TopicScoreStore topicScores;
    private final AuthorAffinityService affinity;
    private final EligibilityService eligibility;
    private final RelationshipService relationships;
    private final SocialContextService socialContext;
    private final SocialActivityStore activityStore;
    private final FeaturedCommentService featuredComments;
    private final FeedSessionService sessions;
    private final FeedLogStore logStore;
    private final ProfileLookup profiles;
    private final NamedParameterJdbcTemplate jdbc;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final MeterRegistry meters;
    private final ObjectProvider<ReelsCarouselProvider> reelsCarousel;
    private final ReactionTypeStore reactionTypes;
    /** Question covers on feed cards (additive 2026-12-25). Optional: without it a question card simply has no picture. */
    private ak.dev.nibras.app.media.service.MediaVariantHydrator coverVariants;

    /** What the person picked at sign-up or in Settings (additive 2026-12-29). Optional: without it the feed works exactly as before. */
    private ak.dev.nibras.app.signup.interests.DeclaredInterestSource declared;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDeclared(ak.dev.nibras.app.signup.interests.DeclaredInterestSource declared) { this.declared = declared; }

    /** Reel watch outcomes (completions per qualified view). Optional: without it the prior completion rate is used, as before. */
    private ak.dev.nibras.app.feed.reels.ReelStore reelStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setReelStore(ak.dev.nibras.app.feed.reels.ReelStore reelStore) { this.reelStore = reelStore; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCoverVariants(ak.dev.nibras.app.media.service.MediaVariantHydrator coverVariants) { this.coverVariants = coverVariants; }

    public FeedPipeline(FeedProperties props, FeedTimelineService timeline, PostHydrator hydrator,
                        PostByIdRepository postRepo, PostTopicIndex topicIndex, PostDiscoveryService discovery,
                        TopicFollowStore topicFollows, TopicScoreStore topicScores, AuthorAffinityService affinity,
                        EligibilityService eligibility, RelationshipService relationships,
                        SocialContextService socialContext, SocialActivityStore activityStore,
                        FeaturedCommentService featuredComments, FeedSessionService sessions, FeedLogStore logStore,
                        ProfileLookup profiles, NamedParameterJdbcTemplate jdbc, ThreadPoolTaskExecutor taskExecutor,
                        MeterRegistry meters, ObjectProvider<ReelsCarouselProvider> reelsCarousel,
                        ReactionTypeStore reactionTypes) {
        this.props = props; this.timeline = timeline; this.hydrator = hydrator; this.postRepo = postRepo;
        this.topicIndex = topicIndex; this.discovery = discovery; this.topicFollows = topicFollows;
        this.topicScores = topicScores; this.affinity = affinity; this.eligibility = eligibility;
        this.relationships = relationships; this.socialContext = socialContext; this.activityStore = activityStore;
        this.featuredComments = featuredComments; this.sessions = sessions; this.logStore = logStore;
        this.profiles = profiles; this.jdbc = jdbc; this.taskExecutor = taskExecutor; this.meters = meters;
        this.reelsCarousel = reelsCarousel;
        this.reactionTypes = reactionTypes;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  entry point
    // ═════════════════════════════════════════════════════════════════════════

    public FeedPage run(Request req) {
        Timer.Sample sample = Timer.start(meters);
        String requestId = "rq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String sessionId = req.sessionId() != null && !req.sessionId().isBlank() ? req.sessionId() : FeedSessionService.newSessionId();
        boolean degraded = false;
        FeedPage page;
        try {
            page = execute(req, requestId, sessionId);
            // For You is never empty: with every source thin or already seen, the newest public posts come back once more
            if (page.items().isEmpty() && req.surface() == Surface.FOR_YOU && (req.cursor() == null || req.cursor().isBlank())) {
                page = execute(req, requestId, sessionId, true);
            }
            page = refill(req, requestId, sessionId, page);
        } catch (RuntimeException e) {
            // Safe fallback (§22.5): the personalised stages failed → chronological following + cached trending,
            // with eligibility intact (execute() applies it in every path), flagged degraded for monitoring.
            log.warn("[FEED] {} pipeline failed, serving degraded fallback: {}", req.surface(), e.toString());
            degraded = true;
            page = fallback(req, requestId, sessionId);
        }
        if (degraded) meters.counter("feed.degraded", "surface", req.surface().name()).increment();
        sample.stop(meters.timer("feed.page.latency", "surface", req.surface().name(), "degraded", String.valueOf(page.degraded())));
        return page;
    }

    /**
     * A page must not come back short, or empty, while older rows exist. A pass can lose everything it found (rows of deleted or
     * hidden posts, authors that are blocked, posts already delivered in this session), and then its cursor already points past them.
     * The next pass simply continues from that cursor, for the missing number of cards, until the page is full, the sources are
     * exhausted (no cursor), or the bounded budget is spent. The session carries "already delivered" across the passes, so nothing
     * repeats, and the page's cursor is the last pass's cursor: every row read before it was consumed (exactly-once for Following).
     */
    private FeedPage refill(Request req, String requestId, String sessionId, FeedPage first) {
        Surface surface = req.surface();
        FeedProperties.Paging cfg = props.getPaging();
        if (cfg.getMaxRefills() <= 0 || !(surface == Surface.FOR_YOU || surface == Surface.FOLLOWING || surface == Surface.FRIENDS)) return first;
        int limit = Math.max(1, Math.min(req.limit(), 50));
        int minWanted = surface == Surface.FOLLOWING ? limit : (int) Math.ceil(limit * Math.min(1.0, cfg.getMinFill()));
        if (cards(first.items()) >= minWanted || first.nextCursor() == null) return first;

        List<StoryDto> items = new ArrayList<>(first.items());
        Set<String> shown = items.stream().filter(s -> s.post() != null).map(s -> s.post().id()).collect(Collectors.toCollection(HashSet::new));
        String cursor = first.nextCursor();
        boolean degraded = first.degraded();
        long deadline = System.nanoTime() + cfg.getRefillBudgetMs() * 1_000_000L;
        for (int round = 0; round < cfg.getMaxRefills() && cursor != null && cards(items) < minWanted && System.nanoTime() < deadline; round++) {
            Request next = new Request(req.viewer(), surface, cursor, Math.max(1, limit - cards(items)), sessionId, req.top(), req.scope(), req.scopeId(), req.mediaOnly());
            FeedPage p = execute(next, requestId, sessionId);
            degraded |= p.degraded();
            for (StoryDto s : p.items()) {
                if (s.post() != null && !shown.add(s.post().id())) continue;
                if (s.post() == null && items.stream().anyMatch(x -> x.post() == null)) continue;      // one Reels unit per page
                items.add(s);
            }
            cursor = p.nextCursor();
        }
        meters.counter("feed.page.refilled", "surface", surface.name()).increment();
        return new FeedPage(first.feedSessionId(), requestId, degraded, first.surface(), items, cursor, items.isEmpty() && cursor == null, first.serverTime());
    }

    private static int cards(List<StoryDto> items) { return (int) items.stream().filter(s -> s.post() != null).count(); }

    private FeedPage fallback(Request req, String requestId, String sessionId) {
        Request chrono = new Request(req.viewer(), Surface.FOLLOWING, req.cursor(), req.limit(), sessionId, false, null, null);
        try {
            FeedPage p = execute(chrono, requestId, sessionId);
            return new FeedPage(p.feedSessionId(), p.requestId(), true, req.surface().name(), p.items(),
                    p.nextCursor(), p.allCaughtUp(), p.serverTime());
        } catch (RuntimeException e) {
            log.error("[FEED] degraded fallback failed too: {}", e.toString());
            return new FeedPage(sessionId, requestId, true, req.surface().name(), List.of(), null, true, Instant.now());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  the pipeline
    // ═════════════════════════════════════════════════════════════════════════

    private FeedPage execute(Request req, String requestId, String sessionId) { return execute(req, requestId, sessionId, false); }

    /** @param revisitSeen the last resort for an empty For You: posts already seen may come back (behind what is new). */
    private FeedPage execute(Request req, String requestId, String sessionId, boolean revisitSeen) {
        UUID viewer = req.viewer();
        Instant now = Instant.now();
        int limit = Math.max(1, Math.min(req.limit(), 50));
        Surface surface = req.surface();
        // Trending is a ranked list, not a time-ordered stream: its cursor carries an offset into the ranking.
        int offset = 0;
        final Instant before = surface == Surface.TRENDING ? null : Cursors.decode("c", req.cursor());
        if (surface == Surface.TRENDING) {
            Instant o = Cursors.decode("t", req.cursor());
            offset = o == null ? 0 : (int) Math.max(0, Math.min(o.toEpochMilli(), 10_000));
        }
        boolean firstPage = req.cursor() == null || req.cursor().isBlank();
        boolean[] degraded = {false};

        Graph graph = relationships.graphOf(viewer);
        ViewerFilter filter = eligibility.filterForRequest(viewer);
        SessionState session = sessions.load(viewer, sessionId);

        // The Reels unit (~120 ms on its own: seven sequential retrieval sources) is independent of the cards, so it
        // starts NOW and runs alongside candidate generation, hydration and ranking instead of after them (perf:
        // For You p50 dropped by the overlap; see docs/perf/BACKEND_PERF.md).
        CompletableFuture<List<?>> reelsEarly = surface == Surface.FOR_YOU && wantsReelsUnit(session, firstPage)
                ? CompletableFuture.supplyAsync(() -> carouselOrEmpty(viewer), taskExecutor) : null;

        long tStage = System.nanoTime();
        // ── 1  candidate generation ─────────────────────────────────────────
        Map<UUID, Cand> pool = new LinkedHashMap<>();
        List<FeedByUserEntity> timelineRows = List.of();
        boolean wantFollowed = surface == Surface.FOR_YOU || surface == Surface.FOLLOWING || surface == Surface.FRIENDS;
        boolean wantSocial = surface == Surface.FOR_YOU || surface == Surface.FRIENDS;
        boolean wantInterest = surface == Surface.FOR_YOU;
        boolean wantDiscovery = surface == Surface.FOR_YOU;
        boolean wantTrending = surface == Surface.FOR_YOU || surface == Surface.TRENDING;

        // §16 soft target: ~40% followed. The window is a little wider than the target because it is must-keep
        // (exactly-once delivery) — the remaining slots go to friend activity, interests, discovery and trending.
        int followedWanted = surface == Surface.FOLLOWING ? limit : (int) Math.ceil(limit * 0.45);
        CompletableFuture<List<FeedByUserEntity>> fTimeline = wantFollowed ? async(() ->
                timeline.followingTimeline(viewer, () -> followedAuthors(graph), firstPage ? null : before, followedWanted),
                "timeline", degraded, true) : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<ActivityRow>> fSocial = wantSocial ? async(() -> socialRows(graph, before, limit * SOCIAL_FETCH_FACTOR),
                "social", degraded, false) : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<UUID>> fInterest = wantInterest ? async(() -> interestIds(viewer, before, limit + limit / 2),
                "interest", degraded, false) : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<UUID>> fDiscovery = wantDiscovery ? async(() -> discoveryIds(viewer, before, limit),
                "discovery", degraded, false) : CompletableFuture.completedFuture(List.of());
        boolean wantLatest = surface == Surface.FOR_YOU && props.getMix().getLatestShare() > 0;
        CompletableFuture<List<UUID>> fLatest = wantLatest ? async(() -> latestPublicIds(viewer, before, props.getMix().getLatestPool()),
                "latest", degraded, false) : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<Map.Entry<UUID, Integer>>> fTrending = wantTrending ? async(() -> trendingIds(req, viewer),
                "trending", degraded, false) : CompletableFuture.completedFuture(List.of());
        CompletableFuture<List<FeedByUserEntity>> fResearch = surface == Surface.RESEARCH
                ? async(() -> entityRows("RESEARCH", before, limit * 2), "research", degraded, true)
                : surface == Surface.QUESTIONS ? async(() -> entityRows("QUESTION", before, limit * 2), "questions", degraded, true)
                : CompletableFuture.completedFuture(List.of());

        timelineRows = fTimeline.join();
        List<ActivityRow> socialRows = fSocial.join();
        List<UUID> interestIds = fInterest.join();
        List<UUID> discoveryIds = fDiscovery.join();
        List<UUID> latestIds = fLatest.join();
        List<Map.Entry<UUID, Integer>> trending = fTrending.join();
        List<FeedByUserEntity> entityRows = fResearch.join();

        tStage = stage("sources", tStage);
        Instant oldestTimeline = timelineRows.isEmpty() ? null : timelineRows.get(timelineRows.size() - 1).getCreatedAt();
        Instant oldestEntity = entityRows.isEmpty() ? null : entityRows.get(entityRows.size() - 1).getCreatedAt();

        // hydrate (request thread: viewer flags come from the SecurityContext)
        List<FeedItemResponse> timelineItems = hydrator.hydrateHomeFeed(timelineRows);
        // research papers and questions fanned into the timeline carry no counters of their own (2026-12-25): the same
        // batched lookup the research / questions surfaces use — at most one query per kind for the page
        Map<UUID, Map<String, Object>> timelineEntityCounters = new HashMap<>();
        // The same lookup also says whether each paper / question is still live: a deleted, unpublished or held one
        // keeps its fanned-out feed_by_user row (30-day TTL) and the hydrator serves the stored copy, so it is dropped
        // here. A failed lookup drops nothing (fail open).
        Set<UUID> goneEntities = new HashSet<>();
        for (String kind : List.of("RESEARCH", "QUESTION")) {
            List<FeedByUserEntity> rows = timelineRows.stream().filter(r -> kind.equals(r.getEntityType())).toList();
            if (rows.isEmpty()) continue;
            Map<UUID, Map<String, Object>> found = new HashMap<>();
            boolean looked = entityLookup(rows, found);
            timelineEntityCounters.putAll(found);
            goneEntities.addAll(goneEntityRows(rows, looked ? found : null));
        }
        Map<UUID, Instant> rowTime = new HashMap<>();
        timelineRows.forEach(r -> rowTime.put(r.getPostId(), r.getCreatedAt()));
        for (FeedItemResponse i : timelineItems) {
            if (goneEntities.contains(i.id())) continue;
            Cand c = pool.computeIfAbsent(i.id(), Cand::new);
            c.item = withEntityCounters(i, timelineEntityCounters.get(i.id())); c.timelineRow = true; c.src.add(Src.FOLLOWED);
            c.storyTime = rowTime.getOrDefault(i.id(), i.createdAt());
        }
        List<FeedItemResponse> entityItems = hydrator.hydrateHomeFeed(entityRows);
        Map<UUID, Map<String, Object>> entityCounters = entityCountersFor(entityRows);
        for (FeedItemResponse i : entityItems) {
            Cand c = pool.computeIfAbsent(i.id(), Cand::new);
            c.item = withEntityCounters(i, entityCounters.get(i.id()));
            c.src.add("RESEARCH".equals(i.entityType()) ? Src.RESEARCH : Src.QUESTION);
            c.storyTime = i.createdAt();
            c.topicId = entityTopic(entityCounters.get(i.id()));
        }

        Map<UUID, Instant> socialTimes = new HashMap<>();
        List<UUID> others = new ArrayList<>();
        for (ActivityRow r : socialRows) {
            if (!pool.containsKey(r.postId()) && !others.contains(r.postId())) others.add(r.postId());
            socialTimes.merge(r.postId(), r.createdAt(), (a, b) -> a.isBefore(b) ? a : b);
        }
        Set<UUID> socialSet = new HashSet<>(others);
        socialRows.forEach(r -> socialSet.add(r.postId()));
        Set<UUID> interestSet = new HashSet<>(interestIds);
        Set<UUID> discoverySet = new HashSet<>(discoveryIds);
        Set<UUID> latestSet = new HashSet<>(latestIds);
        Map<UUID, Integer> trendingN = new HashMap<>();
        trending.forEach(e -> trendingN.put(e.getKey(), e.getValue()));

        LinkedHashSet<UUID> toHydrate = new LinkedHashSet<>();
        toHydrate.addAll(others); toHydrate.addAll(interestIds); toHydrate.addAll(discoveryIds); toHydrate.addAll(latestIds); toHydrate.addAll(trendingN.keySet());
        toHydrate.removeIf(pool::containsKey);
        for (FeedItemResponse i : hydrator.hydrateByIds(new ArrayList<>(toHydrate))) {
            Cand c = pool.computeIfAbsent(i.id(), Cand::new);
            c.item = i;
            c.storyTime = socialTimes.getOrDefault(i.id(), i.createdAt());
        }
        // tag sources (also for rows already in the pool through the followed timeline)
        for (Cand c : pool.values()) {
            if (socialSet.contains(c.id)) c.src.add(Src.SOCIAL);
            if (interestSet.contains(c.id)) c.src.add(Src.INTEREST);
            if (discoverySet.contains(c.id)) c.src.add(Src.DISCOVERY);
            if (latestSet.contains(c.id)) c.src.add(Src.LATEST);
            if (trendingN.containsKey(c.id)) c.src.add(Src.TRENDING);
            if (c.item != null && c.storyTime == null) c.storyTime = c.item.createdAt();
        }
        pool.values().removeIf(c -> c.item == null);

        tStage = stage("hydrate", tStage);
        // canonical posts for status / audience / topic
        List<UUID> postIds = pool.values().stream().filter(c -> "POST".equals(c.item.entityType())).map(c -> c.id).toList();
        Map<UUID, PostByIdEntity> canonical = new HashMap<>();
        if (!postIds.isEmpty()) {
            try { postRepo.findAllById(postIds).forEach(p -> canonical.put(p.getId(), p)); }
            catch (Exception e) { log.debug("[FEED] canonical load failed: {}", e.getMessage()); }
        }
        for (Cand c : pool.values()) {
            c.post = canonical.get(c.id);
            if (c.post != null) c.topicId = c.post.getTopicId();
        }

        tStage = stage("canonical", tStage);
        // ── 2  eligibility (HARD gate) ──────────────────────────────────────
        List<PostFacts> facts = new ArrayList<>(pool.size());
        for (Cand c : pool.values()) {
            PostByIdEntity p = c.post;
            facts.add(new PostFacts(c.id, c.item.authorId(), p == null ? null : p.getStatus(),
                    p == null ? null : p.getVisibility(), c.topicId, c.item.entityType()));
        }
        Set<UUID> ok = eligibility.eligiblePosts(filter, facts, graph.following(), null);
        pool.values().removeIf(c -> !ok.contains(c.id));
        // Explore's grid: only posts with a picture or a video. Before ranking, so the offset cursor pages one list.
        if (req.mediaOnly() && surface == Surface.TRENDING) pool.values().removeIf(c -> !hasVisualMedia(c.item));

        // Trending scopes (§18): topic / community = a topic subtree; region = the viewer's own language community.
        if (surface == Surface.TRENDING && req.scope() != null && !"global".equals(req.scope())) {
            applyTrendingScope(req, pool, viewer);
        }

        tStage = stage("eligibility", tStage);
        // ── 3  social context ───────────────────────────────────────────────
        List<PostRef> refs = new ArrayList<>(pool.size());
        for (Cand c : pool.values()) refs.add(new PostRef(c.id, c.item.authorId(), c.item.entityType(), contentClass(c), isReel(c), c.item.createdAt()));
        Map<UUID, StoryDecision> decisions = Map.of();
        try { decisions = socialContext.assemble(graph, filter, refs, now); }
        catch (Exception e) { log.warn("[FEED] social context failed, continuing without it: {}", e.getMessage()); degraded[0] = true; }
        for (Cand c : pool.values()) {
            c.decision = decisions.get(c.id);
            if (c.decision != null) c.latestSocialAt = c.decision.actions().stream().map(a -> a.action().at())
                    .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        }

        tStage = stage("social", tStage);
        // ── 4/5/6  features + value ─────────────────────────────────────────
        // Explore's grid (media=true) keeps what the viewer has already seen, ranked behind what is new (2026-12-25):
        // with "seen is never repeated" a small network's grid ran dry after a few visits and Explore showed nothing.
        boolean keepSeen = (req.mediaOnly() && surface == Surface.TRENDING) || revisitSeen;
        rank(pool.values(), viewer, graph, filter, session, now, surface, trendingN, keepSeen);
        pool.values().removeIf(c -> c.scored == null);

        tStage = stage("rank", tStage);
        // ── 7  composition ──────────────────────────────────────────────────
        List<Cand> chosen = compose(req, new ArrayList<>(pool.values()), session, limit, offset);

        tStage = stage("compose", tStage);
        // ── 8  delivery ─────────────────────────────────────────────────────
        FeedPage delivered = deliver(req, requestId, sessionId, chosen, session, graph, filter, now, degraded[0],
                oldestTimeline, oldestEntity, firstPage, offset, pool.size(), reelsEarly, revisitSeen);
        stage("deliver", tStage);
        return delivered;
    }

    /** Sub-stage timer inside delivery (perf work: where do the ~100 ms of 'deliver' go?). Returns "now" so calls chain. */
    private long sub(String name, long since) {
        long now = System.nanoTime();
        meters.timer("feed.deliver", "part", name).record(now - since, java.util.concurrent.TimeUnit.NANOSECONDS);
        return now;
    }

    /** Per-stage timer (§22.5 latency budgets): returns "now" so stages chain. */
    private long stage(String name, long since) {
        long now = System.nanoTime();
        meters.timer("feed.stage", "stage", name).record(now - since, java.util.concurrent.TimeUnit.NANOSECONDS);
        return now;
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  candidate sources
    // ═════════════════════════════════════════════════════════════════════════

    private <T> CompletableFuture<List<T>> async(java.util.function.Supplier<List<T>> s, String name, boolean[] degraded, boolean critical) {
        return CompletableFuture.supplyAsync(() -> {
            try { return s.get(); }
            catch (RuntimeException e) {
                if (critical) throw e;
                log.warn("[FEED] source '{}' unavailable: {}", name, e.toString());
                degraded[0] = true;
                return List.<T>of();
            }
        }, taskExecutor);
    }

    /** Friend-activity candidates: the newest live actions of the viewer's strongest actors (§8, §22.2 pull). */
    private List<ActivityRow> socialRows(Graph g, Instant before, int limit) {
        List<UUID> top = relationships.topActors(g, props.getSocial().getTopActorsK());
        if (top.isEmpty()) return List.of();
        Instant since = Instant.now().minus(props.getSocial().getWindowHoursResearch(), ChronoUnit.HOURS);
        return activityStore.recentByActors(top, since, before, limit);
    }

    /** Interest candidates: newest posts in topics the viewer follows or has learned to care about. */
    private List<UUID> interestIds(UUID viewer, Instant before, int limit) {
        LinkedHashSet<Integer> topics = new LinkedHashSet<>(topicScores.topTopics(viewer, 6));
        topics.addAll(topicFollows.followedBy(viewer));
        List<UUID> learned = List.of();
        if (!topics.isEmpty()) {
            Keyset after = before == null ? null : new Keyset(LocalDateTime.ofInstant(before, ZoneOffset.UTC), new UUID(-1L, -1L));
            learned = topicIndex.page(topics, after, limit).stream().map(PostTopicIndex.Entry::postId).toList();
        }
        if (declared == null) return learned;
        // Declared topics matter most while the app knows little about the person, then fade (SignupRules.coldStartMix; tunable, not measured).
        List<UUID> picked;
        try {
            double share = ak.dev.nibras.app.signup.rules.SignupRules.coldStartMix(topicScores.topTopics(viewer, 60).size(), true, 0).declared();
            picked = declared.postIds(viewer, before, (int) Math.ceil(limit * Math.min(1.0, 0.25 + share)));
        } catch (RuntimeException ex) {
            return learned;
        }
        if (picked.isEmpty()) return declared.withoutLess(viewer, learned);
        LinkedHashSet<UUID> merged = new LinkedHashSet<>(picked);
        merged.addAll(learned);
        return declared.withoutLess(viewer, new ArrayList<>(merged));
    }

    /** Discovery + exploration: newest public posts from people the viewer does not follow. */
    private List<UUID> discoveryIds(UUID viewer, Instant before, int limit) {
        List<UUID> ids = discovery.recentPublicPosts(viewer, limit, before).stream()
                .map(PostDiscoveryService.DiscoveredPost::postId).toList();
        if (declared == null) return ids;
        try { return declared.withoutLess(viewer, ids); } catch (RuntimeException ex) { return ids; }
    }

    /**
     * The followed authors the timeline read-through may read: everyone followed when that is within the cap, otherwise the
     * strongest relationships first (the same ranking that picks friend-activity actors), padded with the rest up to the cap.
     */
    private List<UUID> followedAuthors(Graph g) {
        int cap = Math.max(1, props.getTimeline().getPullMaxAuthors());
        Set<UUID> following = g.following();
        if (following.size() <= cap) return new ArrayList<>(following);
        LinkedHashSet<UUID> out = new LinkedHashSet<>();
        try {
            for (UUID id : relationships.topActors(g, cap)) {
                if (following.contains(id)) out.add(id);
                if (out.size() >= cap) break;
            }
        } catch (RuntimeException e) { log.debug("[FEED] top actors for the read-through unavailable: {}", e.getMessage()); }
        for (UUID id : following) { if (out.size() >= cap) break; out.add(id); }
        return new ArrayList<>(out);
    }

    /**
     * The newest public posts and reels by anyone but the viewer, newest first and strictly older than {@code before}. Read from
     * {@code search_documents} (public + approved rows only), which needs no Elasticsearch; the discovery index answers when that
     * query fails. Eligibility (blocks, mutes, audience, status) runs on the result like on every other source.
     */
    private List<UUID> latestPublicIds(UUID viewer, Instant before, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        try {
            return jdbc.queryForList("""
                    SELECT content_id FROM search_documents
                     WHERE content_type IN ('POST','REEL') AND visibility = 'PUBLIC' AND moderation_state = 'APPROVED'
                       AND author_id <> :v AND (CAST(:before AS timestamptz) IS NULL OR published_at < CAST(:before AS timestamptz))
                     ORDER BY published_at DESC LIMIT :n
                    """, new MapSqlParameterSource("v", viewer).addValue("n", n)
                    .addValue("before", before == null ? null : java.sql.Timestamp.from(before)), UUID.class);
        } catch (RuntimeException e) {
            log.debug("[FEED] latest public posts from the search table unavailable, using discovery: {}", e.getMessage());
            return discovery.recentPublicPosts(viewer, n, before).stream().map(PostDiscoveryService.DiscoveredPost::postId).toList();
        }
    }

    /** Trending (§18): unique valid engagers in the window — never raw totals, anti-manipulation by uniqueness. */
    private List<Map.Entry<UUID, Integer>> trendingIds(Request req, UUID viewer) {
        FeedProperties.Trending t = props.getTrending();
        Instant since = Instant.now().minus(t.getWindowHours(), ChronoUnit.HOURS);
        // On For You trending is one ingredient among several (3% of the mix), so it brings only its best few; the
        // Trending surface itself draws a wider pool. Hydrating hundreds of posts per page would blow the latency budget.
        int cap = req.surface() == Surface.TRENDING ? Math.min(t.getPoolSize(), 80) : 12;
        List<Map.Entry<UUID, Integer>> out = new ArrayList<>(
                activityStore.engagersSince(since, t.getMinUniqueEngagers(), cap));
        // Explore's grid (media only): always widen with the newest public photo posts and reels — the engaged pool
        // is mostly text on a young network, and the grid shows only pictures and videos. The velocity score below
        // still decides the order.
        if (req.mediaOnly() && req.surface() == Surface.TRENDING) {
            Set<UUID> have = out.stream().map(Map.Entry::getKey).collect(Collectors.toSet());
            for (PostDiscoveryService.DiscoveredPost d : discovery.recentPublicPosts(viewer, MEDIA_POOL, null, MEDIA_POST_TYPES)) {
                if (have.add(d.postId())) out.add(Map.entry(d.postId(), 0));
            }
            return out;
        }
        // Young networks have little recorded activity yet: widen with the newest public posts and let the
        // engagement-velocity score below decide which of them actually trend.
        if (out.size() < 20 && req.surface() == Surface.TRENDING) {
            Set<UUID> have = out.stream().map(Map.Entry::getKey).collect(Collectors.toSet());
            for (PostDiscoveryService.DiscoveredPost d : discovery.recentPublicPosts(viewer, 60)) {
                if (have.add(d.postId())) out.add(Map.entry(d.postId(), 0));
            }
        }
        return out;
    }

    /**
     * Trending score (§18/§19): weighted engagement per hour, damped by age, normalised and capped so a tiny audience
     * cannot game the ratio. It is ADDED to the personal value so global popularity never overrides relevance.
     */
    private double trendBonus(FeedItemResponse i, int uniqueEngagers, Instant now) {
        double weighted = i.reactionCount() + 3.0 * i.commentCount() + 4.0 * i.shareCount() + 2.0 * i.saveCount() + 0.2 * i.viewCount()
                + 3.0 * uniqueEngagers;
        double ageH = Math.max(1.0, FeedMath.ageHours(i.createdAt(), now));
        double velocity = weighted / Math.pow(ageH, 0.8);
        double cap = props.getTrending().getVelocityCap();
        return Math.min(cap, Math.log1p(velocity)) / cap * 2.0;
    }

    /** Research papers / questions as feed rows (their feed cards are snapshot-based, like fanned-out rows). */
    private List<FeedByUserEntity> entityRows(String kind, Instant before, int limit) {
        MapSqlParameterSource p = new MapSqlParameterSource("lim", limit)
                .addValue("before", before == null ? LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1) : LocalDateTime.ofInstant(before, ZoneOffset.UTC));
        if ("RESEARCH".equals(kind)) {
            return jdbc.query("""
                    SELECT id, researcher_id, title, abstract_text, cover_image_url, published_at FROM researches
                     WHERE status = 'PUBLISHED' AND visibility = 'PUBLIC' AND deleted_at IS NULL
                       AND published_at IS NOT NULL AND published_at < :before
                     ORDER BY published_at DESC LIMIT :lim
                    """, p, (rs, i) -> FeedByUserEntity.builder()
                    .postId(UUID.fromString(rs.getString("id"))).authorId(UUID.fromString(rs.getString("researcher_id")))
                    .createdAt(rs.getObject("published_at", LocalDateTime.class).toInstant(ZoneOffset.UTC))
                    .postType("PUBLICATION").entityType("RESEARCH")
                    .textPreview(preview(rs.getString("title"), rs.getString("abstract_text")))
                    .mediaUrl(rs.getString("cover_image_url")).build());
        }
        return jdbc.query("""
                SELECT id, author_id, title, body, published_at FROM questions
                 WHERE status IN ('OPEN','ANSWERED','PUBLISHED') AND deleted_at IS NULL
                   AND published_at IS NOT NULL AND published_at < :before
                 ORDER BY published_at DESC LIMIT :lim
                """, p, (rs, i) -> FeedByUserEntity.builder()
                .postId(UUID.fromString(rs.getString("id"))).authorId(UUID.fromString(rs.getString("author_id")))
                .createdAt(rs.getObject("published_at", LocalDateTime.class).toInstant(ZoneOffset.UTC))
                .postType("QUESTION").entityType("QUESTION")
                .textPreview(preview(rs.getString("title"), rs.getString("body"))).build());
    }

    private static String preview(String title, String body) {
        String b = body == null ? "" : body.replaceAll("<[^>]+>", " ").trim();
        String s = title + (b.isEmpty() ? "" : " — " + b);
        return s.length() > 280 ? s.substring(0, 280) : s;
    }

    /** Counters and the first topic of research / question rows (post counters don't cover them). */
    private Map<UUID, Map<String, Object>> entityCountersFor(List<FeedByUserEntity> rows) {
        Map<UUID, Map<String, Object>> out = new HashMap<>();
        entityLookup(rows, out);
        return out;
    }

    /**
     * Fills {@code out} with each row's counters, first topic and {@code "live"} — a research paper that is PUBLISHED,
     * not deleted and not held by moderation; a question that is not deleted, not archived and not held.
     *
     * @return {@code false} when the lookup failed (callers that drop rows on it must then keep them)
     */
    private boolean entityLookup(List<FeedByUserEntity> rows, Map<UUID, Map<String, Object>> out) {
        if (rows.isEmpty()) return true;
        boolean research = "RESEARCH".equals(rows.get(0).getEntityType());
        UUID[] ids = rows.stream().map(FeedByUserEntity::getPostId).toArray(UUID[]::new);
        try {
            if (research) {
                jdbc.query("""
                        SELECT r.id, r.reaction_count, r.comment_count, r.save_count, r.share_count, r.view_count,
                               (SELECT rt.topic_id FROM research_topics rt WHERE rt.research_id = r.id ORDER BY rt.topic_id LIMIT 1) AS topic,
                               (r.status = 'PUBLISHED' AND r.deleted_at IS NULL
                                AND (r.moderation_status IS NULL OR r.moderation_status = 'APPROVED')) AS live
                          FROM researches r WHERE r.id = ANY(:ids)
                        """, new MapSqlParameterSource("ids", ids), rs -> {
                    out.put(UUID.fromString(rs.getString("id")), Map.of("r", rs.getLong("reaction_count"), "c", rs.getLong("comment_count"),
                            "s", rs.getLong("save_count"), "sh", rs.getLong("share_count"), "v", rs.getLong("view_count"),
                            "t", rs.getObject("topic") == null ? -1 : rs.getInt("topic"), "live", rs.getBoolean("live")));
                });
            } else {
                jdbc.query("""
                        SELECT q.id, q.answer_count, q.save_count, q.share_count, q.view_count,
                               (SELECT qt.topic_id FROM question_topics qt WHERE qt.question_id = q.id ORDER BY qt.topic_id LIMIT 1) AS topic,
                               (q.deleted_at IS NULL AND q.status <> 'ARCHIVED'
                                AND (q.moderation_status IS NULL OR q.moderation_status = 'APPROVED')) AS live
                          FROM questions q WHERE q.id = ANY(:ids)
                        """, new MapSqlParameterSource("ids", ids), rs -> {
                    out.put(UUID.fromString(rs.getString("id")), Map.of("r", 0L, "c", rs.getLong("answer_count"),
                            "s", rs.getLong("save_count"), "sh", rs.getLong("share_count"), "v", rs.getLong("view_count"),
                            "t", rs.getObject("topic") == null ? -1 : rs.getInt("topic"), "live", rs.getBoolean("live")));
                });
            }
            return true;
        } catch (Exception e) {
            log.debug("[FEED] entity counters unavailable: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Ids of research / question timeline rows to drop: the entity is gone (questions are hard-deleted) or no longer
     * live. {@code lookup == null} means the lookup failed — then nothing is dropped, so an outage never empties Home.
     */
    static Set<UUID> goneEntityRows(List<FeedByUserEntity> rows, Map<UUID, Map<String, Object>> lookup) {
        if (lookup == null) return Set.of();
        Set<UUID> gone = new HashSet<>();
        for (FeedByUserEntity r : rows) {
            if ("POST".equals(r.getEntityType()) || r.getEntityType() == null) continue;
            Map<String, Object> m = lookup.get(r.getPostId());
            if (m == null || !Boolean.TRUE.equals(m.get("live"))) gone.add(r.getPostId());
        }
        return gone;
    }

    private static Integer entityTopic(Map<String, Object> m) {
        if (m == null) return null;
        int t = ((Number) m.get("t")).intValue();
        return t < 0 ? null : t;
    }

    private static FeedItemResponse withEntityCounters(FeedItemResponse i, Map<String, Object> m) {
        if (m == null) return i;
        return new FeedItemResponse(i.id(), i.authorId(), i.author(), i.entityType(), i.postType(), i.textPreview(),
                i.mediaUrl(), i.videoUrl(), ((Number) m.get("r")).longValue(), ((Number) m.get("c")).longValue(),
                ((Number) m.get("v")).longValue(), ((Number) m.get("s")).longValue(), ((Number) m.get("sh")).longValue(),
                i.likedByMe(), i.savedByMe(), i.createdAt(), i.source(), i.rankScore(), i.videoHlsUrl());
    }

    private void applyTrendingScope(Request req, Map<UUID, Cand> pool, UUID viewer) {
        switch (req.scope()) {
            case "topic", "community" -> {
                if (req.scopeId() == null) return;
                Set<Integer> subtree = new HashSet<>(jdbc.queryForList("""
                        WITH RECURSIVE tree AS (SELECT id FROM topics WHERE id = :id
                            UNION ALL SELECT t.id FROM topics t JOIN tree ON t.parent_id = tree.id)
                        SELECT id FROM tree""", new MapSqlParameterSource("id", req.scopeId()), Integer.class));
                pool.values().removeIf(c -> c.topicId == null || !subtree.contains(c.topicId));
            }
            case "region" -> {
                // there is no region on posts: the regional audience is the viewer's own language community
                Profile me = profiles.one(viewer);
                String lang = me == null ? null : normaliseLang(me.language());
                if (lang == null) return;
                pool.values().removeIf(c -> {
                    String l = LanguageDetector.detect(c.item.textPreview()).language();
                    return l != null && !l.equals(lang) && !(lang.equals("ckb") && l.equals("kmr"));
                });
            }
            default -> { }
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  ranking
    // ═════════════════════════════════════════════════════════════════════════

    private void rank(Collection<Cand> cands, UUID viewer, Graph graph, ViewerFilter filter, SessionState session,
                      Instant now, Surface surface, Map<UUID, Integer> trendingCount, boolean keepSeen) {
        FeedProperties.Social sp = props.getSocial();
        FeedProperties.Ranking rp = props.getRanking();

        Profile viewerProfile = profiles.one(viewer);
        String viewerLang = viewerProfile == null ? null : normaliseLang(viewerProfile.language());
        Set<UUID> authors = new HashSet<>();
        cands.forEach(c -> { if (c.item.authorId() != null) authors.add(c.item.authorId()); });
        Map<UUID, Long> aff = affinity.bulkFor(viewer, authors);
        Map<UUID, Actor> authorRel = relationships.resolve(graph, authors);
        Map<Integer, TopicScoreStore.Score> topicMap = topicScores.of(viewer);
        Set<Integer> followedTopics = new HashSet<>(topicFollows.followedBy(viewer));
        Map<UUID, Long> qimp = sessions.qualifiedImpressions(cands.stream().map(c -> c.id).toList());
        Map<UUID, Instant> seenAt = sessions.seenAt(viewer, cands.stream().map(c -> c.id).toList());
        Map<UUID, Instant> deliveredAt = sessions.deliveredAt(viewer, cands.stream().map(c -> c.id).toList());
        // watching: completions per qualified view of the reels in the pool (a small sample says nothing and is left out)
        Map<UUID, Double> completion = Map.of();
        if (reelStore != null) {
            List<UUID> videoIds = cands.stream().filter(c -> isReel(c)).map(c -> c.id).toList();
            try { completion = reelStore.completionRates(videoIds, 10); }
            catch (RuntimeException e) { log.debug("[FEED] reel completion rates unavailable: {}", e.getMessage()); }
        }

        Iterator<Cand> it = cands.iterator();
        while (it.hasNext()) {
            Cand c = it.next();
            FeedItemResponse item = c.item;
            UUID author = item.authorId();
            boolean own = viewer.equals(author);
            boolean followsAuthor = own || graph.follows(author);

            // topic + creator relevance
            TopicScoreStore.Score ts = c.topicId == null ? TopicScoreStore.Score.ZERO : topicMap.getOrDefault(c.topicId, TopicScoreStore.Score.ZERO);
            boolean searched = c.topicId != null && ts.shortTerm() > 1.5;     // a recent search lifts a topic temporarily (§9)
            double topicRel = c.topicId == null ? 0.15
                    : ValueModel.topicRelevance(ts.longTerm(), ts.shortTerm(), followedTopics.contains(c.topicId), searched);
            // language preference (§15): content in the viewer's language is favoured, never forced
            String itemLang = LanguageDetector.detect(item.textPreview()).language();
            if (viewerLang != null && itemLang != null && (itemLang.equals(viewerLang)
                    || (viewerLang.equals("ckb") && itemLang.equals("kmr")))) topicRel = Math.min(1.0, topicRel + 0.10);
            Actor rel = authorRel.get(author);
            double relRel = own ? 0.6 : rel != null && rel.viewerFollows() ? 0.4 + 0.6 * rel.strength() : 0.0;
            relRel = Math.max(-1, Math.min(1, relRel + 0.5 * ValueModel.creatorAffinity(aff.getOrDefault(author, 0L))));

            // explicit negatives ("show fewer like this") soften, never hard-filter (hard ones were removed by eligibility)
            double neg = 0;
            if (author != null && filter.fewerAuthors().contains(author)) neg += 0.6;
            if (c.topicId != null && filter.fewerTopics().contains(c.topicId)) neg += 0.4;

            double risk = QualityRisk.estimate(item.textPreview());
            long imp = Math.max(qimp.getOrDefault(c.id, 0L), item.viewCount());

            // ── social decision + relevance floor (§3.7): a friend's like never rescues weak or spammy content ──
            StoryDecision d = c.decision;
            if (d != null && !followsAuthor) {
                double strongest = d.headlineActors().stream().mapToDouble(Actor::strength).max().orElse(0);
                boolean floor = (topicRel >= sp.getThetaTopic() || strongest >= sp.getThetaRel()) && risk <= sp.getQualityRiskMax();
                if (!floor) { c.decision = null; d = null; }
            }
            if (d != null && risk > sp.getQualityRiskMax()) { c.decision = null; d = null; }   // no amplification of bait

            // ── seen / resurfacing ──
            Instant seen = seenAt.get(c.id);
            boolean seenFlag = seen != null || (session.deliveredPosts.contains(c.id));
            if (seen != null) {
                boolean newActivity = d != null && c.latestSocialAt != null && c.latestSocialAt.isAfter(seen);
                if (newActivity && sessions.wouldResurface(viewer, c.id)) {
                    // allowed back, once per 24 h, because friends did something new
                } else if (!c.timelineRow && !keepSeen) {
                    it.remove();                         // seen discovery content is never repeated
                    continue;
                }
            }
            if (c.src.size() == 1 && c.src.contains(Src.SOCIAL) && d == null) { it.remove(); continue; }   // the friend was the only reason

            boolean untested = !followsAuthor && imp < rp.getAlpha()
                    && FeedMath.ageHours(item.createdAt(), now) < 24;

            ValueModel.Features f = new ValueModel.Features(format(c), contentClass(c), FeedMath.ageHours(item.createdAt(), now),
                    imp, item.reactionCount(), item.commentCount(), item.shareCount(), item.saveCount(), completion.getOrDefault(c.id, 0.0),
                    topicRel, relRel, d == null ? 0 : d.socialBoost(), risk, Math.min(1.0, neg),
                    seenFlag || deliveredAt.containsKey(c.id), untested);
            ValueModel.Scored s = ValueModel.score(f, props);
            if (surface == Surface.TRENDING && c.src.contains(Src.TRENDING)) {
                double bonus = trendBonus(item, trendingCount.getOrDefault(c.id, 0), now);
                s = new ValueModel.Scored(s.score() + bonus, s.scoreWithoutSocial() + bonus, s.pLike(), s.pComment(),
                        s.pShare(), s.pSave(), s.pHide(), s.pSkip(), s.freshness());
            }
            c.detail = s;

            // ── category + story type ──
            Category cat;
            StoryType type;
            List<UUID> headline = List.of();
            if (c.timelineRow || followsAuthor) { cat = Category.FOLLOWED; type = StoryType.ORIGINAL; }
            else if (d != null) {
                cat = Category.FRIEND; type = d.type();
                headline = d.headlineActors().stream().map(Actor::id).toList();
            }
            else if (surface == Surface.TRENDING && c.src.contains(Src.TRENDING)
                    || c.src.contains(Src.TRENDING) && trendingCount.getOrDefault(c.id, 0) >= props.getTrending().getMinUniqueEngagers()) {
                cat = Category.TRENDING; type = StoryType.TRENDING;
            }
            else if (untested) { cat = Category.FRESH; type = StoryType.RECOMMENDED; }
            else { cat = Category.INTEREST; type = StoryType.RECOMMENDED; }
            if (surface == Surface.TRENDING && c.src.contains(Src.TRENDING) && cat != Category.FRIEND) { cat = Category.TRENDING; type = StoryType.TRENDING; }
            if (c.src.contains(Src.RESEARCH) || c.src.contains(Src.QUESTION)) { cat = followsAuthor ? Category.FOLLOWED : Category.INTEREST; type = followsAuthor ? StoryType.ORIGINAL : StoryType.RECOMMENDED; }

            boolean independent = topicRel >= sp.getThetaTopic() && risk <= sp.getQualityRiskMax();
            c.scored = new Candidate(c.id, author, c.topicId, format(c).name(), cat, type, headline,
                    s.score(), s.scoreWithoutSocial(), independent, c.storyTime);
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  composition
    // ═════════════════════════════════════════════════════════════════════════

    private List<Cand> compose(Request req, List<Cand> all, SessionState session, int limit, int offset) {
        Map<UUID, Cand> byId = all.stream().collect(Collectors.toMap(c -> c.id, c -> c, (a, b) -> a, LinkedHashMap::new));
        Surface s = req.surface();

        // strict chronology: the Following timeline promises it
        if (s == Surface.FOLLOWING && !req.top()) {
            return new ArrayList<>(all.stream().sorted(Comparator.comparing((Cand c) -> c.storyTime, Comparator.nullsLast(Comparator.reverseOrder())))
                    .limit(limit).toList());
        }
        // For You keeps a fixed share of the page for the NEWEST public posts, chronological, whatever their score: a new post
        // with no engagement yet must still show up. They are set aside here, the rest is composed as usual, and they are
        // woven back in at even spacing at the end.
        List<Cand> latest = s == Surface.FOR_YOU ? pickLatest(all, limit, session) : List.of();
        if (!latest.isEmpty()) {
            Set<UUID> latestIds = latest.stream().map(c -> c.id).collect(Collectors.toSet());
            all = all.stream().filter(c -> !latestIds.contains(c.id)).collect(Collectors.toCollection(ArrayList::new));
            byId = all.stream().collect(Collectors.toMap(c -> c.id, c -> c, (a, b) -> a, LinkedHashMap::new));
        }
        final Map<UUID, Cand> byIdFinal = byId;
        // §12.3 two-stage ranking: the light score already ran for everyone; only the best `preRankKeep` reach the
        // composer (followed rows are must-keep and always pass).
        List<Candidate> sorted = all.stream().map(c -> c.scored)
                .sorted(Comparator.comparingDouble(Candidate::score).reversed())
                .skip(s == Surface.TRENDING ? offset : 0)
                .filter(new java.util.function.Predicate<>() {
                    int kept = 0;
                    public boolean test(Candidate c) { return byIdFinal.get(c.postId()).timelineRow || kept++ < props.getRanking().getPreRankKeep(); }
                }).toList();

        // must-keep: the followed timeline window (exactly-once); the rest compete for the remaining slots
        List<Candidate> keep = sorted.stream().filter(c -> byIdFinal.get(c.postId()).timelineRow).toList();
        List<Candidate> rest = sorted.stream().filter(c -> !byIdFinal.get(c.postId()).timelineRow).toList();
        int extra = Math.max(0, limit - keep.size() - latest.size());

        // Each composition category brings its best candidates to the contest — a global top-N by raw score would
        // starve the categories (friend activity, discovery) whose whole point is to add something the score alone
        // would not pick. The composer's soft targets and slot budget then decide who earns the slots.
        int perCat = Math.max(4, (int) Math.ceil(extra * 0.7));
        Map<Category, List<Candidate>> byCat = new EnumMap<>(Category.class);
        for (Candidate c : rest) byCat.computeIfAbsent(c.category(), k -> new ArrayList<>()).add(c);
        List<Candidate> pool = new ArrayList<>(keep);
        for (List<Candidate> l : byCat.values()) pool.addAll(l.stream().limit(perCat).toList());
        pool.sort(Comparator.comparingDouble(Candidate::score).reversed());

        // dry run on a copy: which of the others earn a slot, honouring every cap?
        SessionState trial = session.copy();
        FeedComposer.Mode mode = s == Surface.FRIENDS ? FeedComposer.Mode.FRIENDS : FeedComposer.Mode.FOR_YOU;
        FeedComposer.Result dry = FeedComposer.compose(pool, pool.size(), trial, props, mode);
        Set<UUID> keepIds = keep.stream().map(Candidate::postId).collect(Collectors.toSet());
        List<Candidate> picked = new ArrayList<>();
        int others = 0;
        for (Candidate c : dry.items()) {
            if (keepIds.contains(c.postId())) { picked.add(c); continue; }
            if (others < extra) { picked.add(c); others++; }
        }
        // final pass over exactly that set, against the REAL session state
        FeedComposer.Result fin = FeedComposer.compose(picked, picked.size(), session, props, mode);
        List<Cand> out = new ArrayList<>();
        for (Candidate c : fin.items()) {
            Cand cand = byIdFinal.get(c.postId());
            cand.scored = c;                                   // keeps demotion (RECOMMENDED) if the budget demoted it
            if (!c.isFriendStory() && cand.scored.storyType() == StoryType.RECOMMENDED && cand.decision != null
                    && cand.scored.category() == Category.INTEREST && !cand.timelineRow) {
                cand.decision = null;                          // demoted: the friend header is removed with it
            }
            out.add(cand);
        }
        return weaveLatest(out, latest);
    }

    /**
     * The newest public posts, one per author, at most {@code ceil(limit × mix.latestShare)}. Followed-timeline rows are not taken
     * (they are already on the page); a post that is not publicly visible, or whose canonical row is unknown, is never a pick.
     */
    private List<Cand> pickLatest(List<Cand> all, int limit, SessionState session) {
        int slots = LatestSlots.slots(limit, props.getMix().getLatestShare());
        if (slots <= 0) return List.of();
        List<Cand> eligible = new ArrayList<>();
        for (Cand c : all) {
            if (c.timelineRow || !c.src.contains(Src.LATEST) || c.scored == null || c.post == null || !"POST".equals(c.item.entityType())) continue;
            if (session.deliveredPosts.contains(c.id)) continue;          // one story per post per session, like every other pick
            String vis = c.post.getVisibility();
            if (vis != null && !"PUBLIC".equalsIgnoreCase(vis)) continue;
            eligible.add(c);
        }
        List<Cand> picked = LatestSlots.pick(eligible, slots, c -> c.item.createdAt(), c -> c.item.authorId());
        for (Cand c : picked) {                                                 // they bypass the composer, so the session is told here
            session.deliveredPosts.add(c.id);
            session.delivered++;
            session.sinceReelsUnit++;
        }
        return picked;
    }

    private static List<Cand> weaveLatest(List<Cand> composed, List<Cand> latest) { return LatestSlots.weave(composed, latest); }

    // ═════════════════════════════════════════════════════════════════════════
    //  delivery
    // ═════════════════════════════════════════════════════════════════════════

    private FeedPage deliver(Request req, String requestId, String sessionId, List<Cand> chosen, SessionState session,
                             Graph graph, ViewerFilter filter, Instant now, boolean degraded,
                             Instant oldestTimeline, Instant oldestEntity, boolean firstPage, int offset, int poolSize,
                             CompletableFuture<List<?>> reelsEarly, boolean revisitSeen) {
        UUID viewer = req.viewer();
        long tp = System.nanoTime();

        // resurfacing guard: a seen post may only come back once per 24 h — except on Explore's grid (media=true), which
        // keeps seen posts behind the new ones (rank: keepSeen) so it never runs dry
        if (!revisitSeen && !(req.mediaOnly() && req.surface() == Surface.TRENDING)) {
            Map<UUID, Instant> seenNow = sessions.seenAt(viewer, chosen.stream().map(c -> c.id).toList());
            chosen.removeIf(c -> seenNow.containsKey(c.id) && !c.timelineRow && !sessions.tryResurface(viewer, c.id));
        }
        tp = sub("seen", tp);

        // profiles + featured comments for the cards we will really show (parallel)
        Set<UUID> authorIds = chosen.stream().map(c -> c.item.authorId()).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, Profile> authorProfiles = profiles.bulk(authorIds);
        Profile me = profiles.one(viewer);
        String viewerLang = me == null ? null : normaliseLang(me.language());
        tp = sub("profiles", tp);

        // the Reels carousel is independent of the cards: fetch it while the featured comments load
        CompletableFuture<List<?>> reelsF = reelsEarly;
        // featured comments: ONE batched selection for the page (one profile + one counter lookup, comment partitions
        // read in parallel) instead of one selection per card
        List<FeaturedCommentService.Request> fcReqs = new ArrayList<>();
        for (Cand c : chosen) {
            if (!"POST".equals(c.item.entityType()) || (c.item.commentCount() <= 0 && c.decision == null)) continue;
            Map<UUID, Actor> socialActors = new HashMap<>();
            if (c.decision != null) c.decision.actions().forEach(a -> socialActors.put(a.actor().id(), a.actor()));
            fcReqs.add(new FeaturedCommentService.Request(c.id, c.item.authorId(), socialActors));
        }
        CompletableFuture<Map<UUID, List<FeaturedComment>>> fcAll = fcReqs.isEmpty() ? null
                : CompletableFuture.supplyAsync(() -> featuredComments.selectAll(viewer, filter, fcReqs, viewerLang), taskExecutor);

        List<UUID> shownIds = chosen.stream().map(c -> c.id).toList();
        Map<UUID, String> myReactions = safe(() -> reactionTypes.forViewer(viewer, shownIds), Map.of());
        Map<UUID, List<String>> topTypes = safe(() -> reactionTypes.topTypes(shownIds), Map.of());
        tp = sub("reactions", tp);

        Map<UUID, List<FeaturedComment>> fcMap = Map.of();
        if (fcAll != null) { try { fcMap = fcAll.join(); } catch (Exception ignored) { /* featured comments are an enrichment */ } }

        // question covers: one lookup + one variant batch for the page (approved covers only)
        Map<UUID, MediaDto> covers = questionCovers(chosen.stream().filter(c -> "QUESTION".equals(c.item.entityType())).map(c -> c.id).toList());

        List<StoryDto> stories = new ArrayList<>(chosen.size());
        List<FeedLogStore.StoryLog> log = new ArrayList<>();
        int rank = 0;
        Instant oldestDelivered = null;
        for (Cand c : chosen) {
            List<FeaturedComment> comments = fcMap.getOrDefault(c.id, List.of());
            // a friend's comment is the reason the post is here: if it vanished, a comment-driven story must not stay
            if (c.scored.storyType() == StoryType.FRIEND_COMMENTED
                    && comments.stream().noneMatch(FeaturedComment::social) && !c.timelineRow) {
                continue;
            }
            String storyId = "st_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            StoryDto dto = toStory(storyId, c, comments, authorProfiles, graph, viewer, myReactions, topTypes, covers.get(c.id));
            stories.add(dto);
            List<String> reasons = reasonCodes(c);
            log.add(new FeedLogStore.StoryLog(requestId, sessionId, viewer, c.id, req.surface().name(),
                    c.scored.storyType().name(), String.join(",", reasons), rank++, c.scored.score(), props.getRanking().getModelVersion()));
            if (c.storyTime != null && (oldestDelivered == null || c.storyTime.isBefore(oldestDelivered))) oldestDelivered = c.storyTime;
            meters.counter("feed.story", "type", c.scored.storyType().name(), "surface", req.surface().name()).increment();
        }

        tp = sub("featured_join", tp);
        // Reels unit (§16): a carousel of 3–5 Reels, roughly every ten stories
        if (reelsF != null) insertReels(reelsF, stories, session);
        tp = sub("carousel_join", tp);

        sessions.markDelivered(viewer, chosen.stream().map(c -> c.id).toList());
        sessions.save(viewer, sessionId, session);
        tp = sub("session_save", tp);
        try { logStore.logStories(log); } catch (Exception e) { FeedPipeline.log.debug("[FEED] story log skipped: {}", e.getMessage()); }
        sub("story_log", tp);

        // ── cursor ──────────────────────────────────────────────────────────
        // Followed rows are must-keep, so when the window had any they ARE the cursor: every one was consumed, and
        // nothing older than the oldest of them may be skipped. Only when the followed graph is exhausted do the
        // time-keyed friend / interest / discovery stories carry the cursor further back.
        String nextCursor;
        boolean caughtUp;
        if (req.surface() == Surface.TRENDING) {
            int consumed = offset + Math.max(chosen.size(), stories.isEmpty() ? 0 : 1);
            boolean more = poolSize > chosen.size() && !stories.isEmpty();
            nextCursor = more ? Cursors.encode("t", Instant.ofEpochMilli(consumed)) : null;
            caughtUp = stories.isEmpty();
        } else {
            Instant next = oldestEntity != null ? oldestEntity : oldestTimeline != null ? oldestTimeline : oldestDelivered;
            Instant prev = Cursors.decode("c", req.cursor());
            if (prev != null && next != null && !next.isBefore(prev)) next = null;     // no progress → the end
            nextCursor = next == null ? null : Cursors.encode("c", next);
            caughtUp = stories.isEmpty() && next == null;
        }
        return new FeedPage(sessionId, requestId, degraded, req.surface().name(), stories, nextCursor, caughtUp, now);
    }

    private boolean wantsReelsUnit(SessionState session, boolean firstPage) {
        return reelsCarousel.getIfAvailable() != null
                && (firstPage && session.delivered == 0 || session.sinceReelsUnit >= props.getMix().getReelsUnitEvery());
    }

    private List<?> carouselOrEmpty(UUID viewer) {
        ReelsCarouselProvider provider = reelsCarousel.getIfAvailable();
        if (provider == null) return List.of();
        try {
            FeedProperties.Mix mix = props.getMix();
            return provider.carousel(viewer, Math.max(mix.getReelsUnitMin(), Math.min(mix.getReelsUnitMax(), 4)));
        } catch (Exception e) {
            log.debug("[FEED] reels unit skipped: {}", e.getMessage());
            return List.of();
        }
    }

    /** The Reels unit (§16): a carousel of 3–5 Reels, roughly every ten stories, placed near the top third of the page. */
    private void insertReels(CompletableFuture<List<?>> future, List<StoryDto> stories, SessionState session) {
        if (stories.isEmpty()) return;
        try {
            List<?> cards = future.join();
            if (cards == null || cards.size() < props.getMix().getReelsUnitMin()) return;
            int at = Math.min(5, stories.size());
            stories.add(at, new StoryDto("st_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), "REELS_UNIT",
                    StoryType.REELS_UNIT.name(), null, null, null, List.of("REELS_UNIT"), cards));
            session.sinceReelsUnit = 0;
            session.categoryCounts.merge(Category.REELS_UNIT, 1, Integer::sum);
        } catch (Exception e) {
            log.debug("[FEED] reels unit skipped: {}", e.getMessage());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  mapping to the API shape (§24.1)
    // ═════════════════════════════════════════════════════════════════════════

    private StoryDto toStory(String storyId, Cand c, List<FeaturedComment> comments, Map<UUID, Profile> authors,
                             Graph graph, UUID viewer, Map<UUID, String> myReactions, Map<UUID, List<String>> topTypes,
                             MediaDto cover) {
        FeedItemResponse i = c.item;
        StoryType type = c.scored.storyType();
        StoryDecision d = c.decision;

        SocialContextDto social = null;
        if (d != null) {
            boolean header = type.isFriendActivity();
            social = new SocialContextDto(primaryName(d.primary()), header ? "HEADER" : "FOOTER",
                    d.headlineActors().stream().map(a -> new ActorDto(a.id().toString(), a.displayName(), a.avatarUrl(), a.tier().name())).toList(),
                    d.totalActorCount(), headline(d, type));
        }

        List<String> namedLikers = new ArrayList<>();
        if (d != null) {
            for (EligibleAction ea : d.actions()) {
                if ((ea.action().type() == ActionType.LIKE || ea.action().type() == ActionType.REACTION)
                        && ea.actor().displayName() != null && !namedLikers.contains(ea.actor().displayName())
                        && namedLikers.size() < 2) namedLikers.add(ea.actor().displayName());
            }
        }

        Profile ap = authors.get(i.authorId());
        AuthorSummary as = i.author();
        AuthorCard author = new AuthorCard(str(i.authorId()), as == null ? null : as.username(),
                ap != null && ap.displayName() != null ? ap.displayName() : (as == null ? null : as.fullName()),
                ap != null && ap.avatarUrl() != null ? ap.avatarUrl() : (as == null ? null : as.profileImage()),
                ap == null ? null : ap.role(), ap != null && ap.verified(),
                i.authorId() != null && !viewer.equals(i.authorId()) && graph.follows(i.authorId()));

        LanguageDetector.Result lang = LanguageDetector.detect(i.textPreview());
        boolean truncated = i.textPreview() != null && i.textPreview().length() >= 270;
        List<MediaDto> media = new ArrayList<>();
        if (i.media() != null && !i.media().isEmpty()) {
            // Create flow: every item with its own shape and the author's display choices (one hydration per page, no per-card query).
            boolean firstVideo = true;
            for (var m : i.media()) {
                boolean video = "VIDEO".equalsIgnoreCase(m.type());
                String hls = video && firstVideo ? i.videoHlsUrl() : null;
                if (video) firstVideo = false;
                media.add(new MediaDto(m.type(), m.url(), hls, video ? (m.posterUrl() != null ? m.posterUrl() : i.mediaUrl()) : null, m.width(), m.height(), m.aspectRatio(),
                        m.fitMode(), m.focal(), m.blurhash(), m.thumbhash(), m.dominantColor(), m.altText(), m.durationMs(), m.status()));
            }
        } else if (i.videoUrl() != null || i.videoHlsUrl() != null) {
            // an eligible (published, visible) post's own media: approved when it has an address
            media.add(new MediaDto("VIDEO", i.videoUrl(), i.videoHlsUrl(), i.mediaUrl(), null, null, null, null, null, null, null, null, null, null,
                    ak.dev.nibras.app.post.dto.PostMediaDto.statusOf(null, false, i.videoUrl())));
        } else if (i.mediaUrl() != null) {
            media.add(new MediaDto("IMAGE", i.mediaUrl(), null, null, null, null, null, null, null, null, null, null, null, null,
                    ak.dev.nibras.app.post.dto.PostMediaDto.statusOf(null, false, i.mediaUrl())));
        }
        // a question's cover (approved only) is its card picture; research already rides mediaUrl (cover_image_url)
        if (media.isEmpty() && cover != null) media.add(cover);

        Map<String, Object> research = null;
        if ("RESEARCH".equals(i.entityType())) research = Map.of("title", i.textPreview() == null ? "" : i.textPreview().split(" — ")[0]);

        PostCard post = new PostCard(i.id().toString(), cardType(c), i.postType(), i.entityType(), i.createdAt(), lang.language(), lang.direction(), author,
                new TextBlock(i.textPreview(), truncated, lang.language(), lang.direction()), media, research,
                new CountsDto(i.reactionCount(), i.commentCount(), i.shareCount(), i.saveCount(), i.viewCount()),
                new ReactionSummary(topTypes.getOrDefault(i.id(), i.reactionCount() > 0 ? List.of("LIKE") : List.of()),
                        i.likedByMe() ? myReactions.getOrDefault(i.id(), "LIKE") : null, namedLikers),
                new ViewerState(i.savedByMe(), i.likedByMe() ? myReactions.getOrDefault(i.id(), "LIKE") : null),
                i.layout(), i.commentsOff(), i.likeCountHidden(), i.allowDownload());

        List<FeaturedCommentDto> fcs = comments.stream().map(fc -> {
            var cc = fc.comment();
            LanguageDetector.Result cl = LanguageDetector.detect(cc.text());
            ActorDto who = cc.socialActor() != null
                    ? new ActorDto(cc.authorId().toString(), cc.socialActor().displayName(), cc.socialActor().avatarUrl(), cc.socialActor().tier().name())
                    : new ActorDto(cc.authorId().toString(), null, null, null);
            return new FeaturedCommentDto(cc.commentId().toString(), who,
                    cc.text().length() > 300 ? cc.text().substring(0, 300) : cc.text(), cc.createdAt(), fc.social(), fc.reason(),
                    cl.language(), cl.direction(), Map.of("likes", (long) cc.likes(), "replies", (long) cc.replies()));
        }).toList();

        return new StoryDto(storyId, "POST", type.name(), post, social, fcs, reasonCodes(c), null);
    }

    /**
     * The approved cover of each question on the page as a feed media item (docs/feed/FEED_V2.md, additive 2026-12-25).
     * One SELECT and one variant batch for the whole page. A cover still in review, still processing or removed gives
     * nothing — exactly what the question page shows anyone but its author. Any failure just leaves the cards bare.
     */
    Map<UUID, MediaDto> questionCovers(List<UUID> questionIds) {
        if (coverVariants == null || questionIds == null || questionIds.isEmpty()) return Map.of();
        try {
            Map<UUID, UUID> coverOf = new HashMap<>();
            jdbc.query("SELECT id, cover_media_id FROM questions WHERE id = ANY(:ids) AND cover_media_id IS NOT NULL AND deleted_at IS NULL",
                    new MapSqlParameterSource("ids", questionIds.toArray(UUID[]::new)),
                    rs -> { coverOf.put(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("cover_media_id"))); });
            if (coverOf.isEmpty()) return Map.of();
            Map<UUID, ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet> sets = coverVariants.load(new HashSet<>(coverOf.values()));
            Map<UUID, MediaDto> out = new HashMap<>();
            coverOf.forEach((q, asset) -> { MediaDto m = coverMedia(sets.get(asset)); if (m != null) out.put(q, m); });
            return out;
        } catch (Exception e) {
            log.debug("[FEED] question covers unavailable: {}", e.getMessage());
            return Map.of();
        }
    }

    /** A visible, processed cover → an IMAGE media item with its real shape and placeholders; anything else → null. */
    static MediaDto coverMedia(ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet set) {
        if (set == null || set.hidden()) return null;
        String url = ak.dev.nibras.app.media.dto.MediaVariants.primaryUrl(set.variants() == null ? Map.of() : set.variants());
        if (url == null) return null;
        Integer w = set.width(), h = set.height();
        Double ratio = w == null || h == null || w <= 0 || h <= 0 ? null : Math.round(w * 10000.0 / h) / 10000.0;
        return new MediaDto("IMAGE", url, null, null, w, h, ratio, "FILL", null, set.blurhash(), set.thumbhash(), set.dominantColor(), null, null,
                ak.dev.nibras.app.post.dto.PostMediaDto.APPROVED);   // visible + processed, checked above
    }

    private List<String> reasonCodes(Cand c) {
        List<String> r = new ArrayList<>();
        StoryType t = c.scored.storyType();
        if (c.decision != null) r.addAll(c.decision.reasonCodes()); else r.add(t.name());
        if (c.src.contains(Src.INTEREST)) r.add("TOPIC_MATCH");
        if (c.src.contains(Src.TRENDING)) r.add("TRENDING");
        if (c.src.contains(Src.DISCOVERY) && !r.contains("TOPIC_MATCH")) r.add("DISCOVERY");
        if (c.scored.category() == Category.FRESH) r.add("NEW_CONTENT");
        return r.stream().distinct().toList();
    }

    /** Headline i18n key + params per spec §4.9 — the client translates; the server only picks key and values. */
    public static HeadlineDto headline(StoryDecision d, StoryType type) {
        String base = switch (d.primary()) {
            case LIKE -> "liked"; case REACTION -> "reacted"; case COMMENT -> "commented"; case REPLY -> "replied";
            case SHARE -> "shared"; case ANSWER -> "answered";
        };
        if (type == StoryType.FRIEND_REEL_ACTIVITY) base = "reel." + base;
        List<Actor> named = d.headlineActors();
        int others = Math.max(0, d.totalActorCount() - named.size());
        Map<String, Object> params = new LinkedHashMap<>();
        if (named.size() == 1 && others == 0) {
            params.put("name", named.get(0).displayName());
            return new HeadlineDto("social." + base + ".one", params);
        }
        if (named.size() == 2 && others == 0) {
            params.put("a", named.get(0).displayName());
            params.put("b", named.get(1).displayName());
            return new HeadlineDto("social." + base + ".two", params);
        }
        params.put("a", named.get(0).displayName());
        if (named.size() > 1) params.put("b", named.get(1).displayName());
        params.put("count", others);
        return new HeadlineDto("social." + base + ".many", params);
    }

    private static String primaryName(ActionType a) {
        return switch (a) {
            case LIKE -> "LIKED"; case REACTION -> "REACTED"; case COMMENT -> "COMMENTED"; case REPLY -> "REPLIED";
            case SHARE -> "SHARED"; case ANSWER -> "ANSWERED";
        };
    }

    // ── small classifiers ────────────────────────────────────────────────────

    private static boolean isReel(Cand c) { return "REEL".equalsIgnoreCase(c.item.postType()); }

    /** A picture or a video the grid can show: an IMAGE / VIDEO item, or (rows without a media list) a photo post's
     *  image / a reel's video. Voice posts and text posts are not. */
    static boolean hasVisualMedia(FeedItemResponse i) {
        if (i == null || !"POST".equals(i.entityType())) return false;
        if (i.media() != null && !i.media().isEmpty()) {
            return i.media().stream().anyMatch(m -> m != null
                    && ("IMAGE".equalsIgnoreCase(m.type()) || "VIDEO".equalsIgnoreCase(m.type())));
        }
        if ("REEL".equalsIgnoreCase(i.postType())) return i.videoUrl() != null || i.mediaUrl() != null;
        return "EMBEDDED".equalsIgnoreCase(i.postType()) && i.mediaUrl() != null;
    }

    private static ContentClass contentClass(Cand c) {
        String e = c.item.entityType();
        if ("RESEARCH".equals(e)) return ContentClass.RESEARCH;
        if ("QUESTION".equals(e)) return ContentClass.DISCUSSION;
        return isReel(c) ? ContentClass.REEL : ContentClass.GENERAL;
    }

    private static Format format(Cand c) {
        String e = c.item.entityType();
        if ("RESEARCH".equals(e)) return Format.RESEARCH;
        if ("QUESTION".equals(e)) return Format.QA;
        if (isReel(c)) return Format.REEL;
        if (c.item.videoUrl() != null) return Format.VIDEO;
        if (c.item.mediaUrl() != null) return Format.IMAGE;
        return Format.TEXT;
    }

    private static String cardType(Cand c) {
        Format f = format(c);
        return f == Format.QA ? "QUESTION" : f.name();
    }

    private static <T> T safe(java.util.function.Supplier<T> s, T fallback) {
        try { return s.get(); } catch (Exception e) { return fallback; }
    }

    private static String str(UUID u) { return u == null ? null : u.toString(); }

    private static String normaliseLang(String l) {
        if (l == null) return null;
        String x = l.toLowerCase();
        if (x.startsWith("ku") || x.equals("ckb")) return "ckb";
        if (x.startsWith("ar")) return "ar";
        if (x.startsWith("en")) return "en";
        return x;
    }
}
