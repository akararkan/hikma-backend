package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.service.FollowingIdsCache;
import ak.dev.nibras.app.post.cassandra.entity.FeedByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReelsByDayEntity;
import ak.dev.nibras.app.post.cassandra.service.FeedRankingService.RankSignals;
import ak.dev.nibras.app.post.cassandra.service.FeedRankingService.Scored;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * The ranked home feed — multi-stage recommendation pipeline over the
 * existing fanout-on-write timeline, per the modern-feed architecture
 * (candidate generation → safety filtering → scoring → diversity
 * re-ranking → delivery).
 *
 * <h3>Stage 1 — candidate generation (parallel, bounded)</h3>
 * <ul>
 *   <li><b>Social graph</b>: the viewer's {@code feed_by_user} window
 *       (posts + research + questions from followed accounts, own posts
 *       merged) — the same chronological keyset window as before, so
 *       cursor pagination stays stateless and loss-free.</li>
 *   <li><b>Exploration</b> (first page only): the discovery slice — trending
 *       reels PLUS the newest public posts (via the ES discovery pool), all
 *       from authors the viewer does NOT follow. Normally ~a quarter of the
 *       page; tops the page up whenever the social graph can't fill it, and
 *       expands to the whole page for cold-start users — a new account sees
 *       a real feed before following anyone, like any social network.</li>
 * </ul>
 *
 * <h3>Stage 2 — safety filtering</h3>
 * Blocked-author items are dropped at read time (fanout rows written
 * before a block, and explore/global candidates, can otherwise leak
 * through), and muted authors get the same treatment — a mute is a soft
 * block, hidden everywhere but reversible. Deleted posts are already
 * dropped by hydration.
 *
 * <h3>Stage 3 — scoring, Stage 4 — diversity</h3>
 * Delegated to {@link FeedRankingService}: engagement (log-damped) +
 * affinity (interest graph, including negative quick-skip signals) +
 * freshness half-life + relationship boosts, then a
 * max-2-consecutive-per-author re-rank. Before scoring, the seen set is
 * resolved from the view-dedupe keys: already-opened discovery candidates
 * are dropped outright, already-opened in-network rows are score-damped —
 * the feed stops re-showing what the viewer has seen.
 *
 * <h3>Pagination contract</h3>
 * Ranking happens strictly <i>within</i> the chronological window, and
 * {@code nextCursor} is computed from the RAW window (its oldest row), so
 * every timeline row is delivered exactly once regardless of rank order.
 * Legacy clients that derive the cursor from the last array element get
 * {@link #pinOldestTimelineLast} applied by the controller.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HomeFeedService {

    private static final int EXPLORE_MIN        = 1;
    /** Normal ceiling ~a quarter of a 20-item page — visible discovery without
     *  drowning the social graph. (The quota separately expands to fill
     *  whatever part of the page the graph left empty — see exploreItems.) */
    private static final int EXPLORE_MAX        = 6;
    private static final int EXPLORE_POOL_MULT  = 3;

    private final FeedTimelineService         feedTimeline;
    private final PostHydrator                hydrator;
    private final ReelFeedService             reelFeedService;
    private final FeedRankingService          ranking;
    private final AuthorAffinityService       affinityService;
    private final FollowingIdsCache           followingIdsCache;
    private final UserBlockRepository         blockRepo;
    private final UserFollowRepository        followRepo;
    private final ThreadPoolTaskExecutor      taskExecutor;
    private final ak.dev.nibras.app.admin.feed.FeedTuningService feedTuning;
    private final ak.dev.nibras.app.post.search.service.PostDiscoveryService discoveryService;
    private final ak.dev.nibras.app.settings.privacy.service.MuteService muteService;
    private final org.springframework.data.redis.core.StringRedisTemplate redis;

    /** Ranked page + the stateless continuation cursor. */
    public record RankedFeed(List<FeedItemResponse> items,
                             Instant nextCursor) {}

    public RankedFeed rankedHomeFeed(UUID viewer, int pageSize, Instant cursor) {
        return rankedHomeFeed(viewer, pageSize, cursor, feedTuning.effective(viewer));
    }

    /**
     * Knob-explicit variant — the admin preview endpoint shadow-scores a real
     * user's feed under proposed knobs without touching the stored config.
     */
    public RankedFeed rankedHomeFeed(UUID viewer, int pageSize, Instant cursor,
                                     ak.dev.nibras.app.post.cassandra.service.FeedRankingService.Knobs knobs) {
        boolean firstPage = cursor == null;
        Instant now = Instant.now();

        // ── Stage 1: candidate generation (sources fetched in parallel; any
        //    source failing degrades to empty rather than failing the feed) ──
        CompletableFuture<List<FeedByUserEntity>> timelineF = CompletableFuture.supplyAsync(
                () -> firstPage ? feedTimeline.homeFeed(viewer, pageSize)
                                : feedTimeline.homeFeedAfter(viewer, cursor, pageSize),
                taskExecutor);
        List<FeedByUserEntity> timelineRows = joinOrEmpty(timelineF, "timeline");

        // Continuation cursor from the RAW window — rank order never leaks
        // into pagination (rows are createdAt DESC; last = oldest).
        Instant nextCursor = timelineRows.isEmpty()
                ? null
                : timelineRows.get(timelineRows.size() - 1).getCreatedAt();

        // Hydration runs on the request thread — it resolves likedByMe /
        // savedByMe through the SecurityContext, which async threads lack.
        List<FeedItemResponse> timelineItems = hydrator.hydrateHomeFeed(timelineRows);

        Set<UUID> followingSet = new HashSet<>(followingIdsCache.getFilteredFollowingIds(viewer));
        List<FeedItemResponse> exploreItems = firstPage
                ? exploreItems(viewer, pageSize, followingSet, timelineItems)
                : List.of();

        // ── Stage 2: safety filter — drop blocked AND muted authors at read
        //    time (a mute is a soft block: hidden everywhere, reversible) ──
        Set<UUID> authorIds = new LinkedHashSet<>();
        timelineItems.forEach(i -> { if (i.authorId() != null) authorIds.add(i.authorId()); });
        exploreItems.forEach(i ->  { if (i.authorId() != null) authorIds.add(i.authorId()); });
        Set<UUID> hidden = new HashSet<>(blockedAmong(viewer, authorIds));
        try {
            hidden.addAll(muteService.mutedIds(viewer));
        } catch (Exception e) {
            log.debug("[FEED] mute lookup unavailable, continuing without mute filter");
        }
        if (!hidden.isEmpty()) {
            timelineItems = timelineItems.stream().filter(i -> !hidden.contains(i.authorId())).toList();
            exploreItems  = exploreItems.stream().filter(i -> !hidden.contains(i.authorId())).toList();
            authorIds.removeAll(hidden);
        }

        // Seen set — the recorded-view dedupe keys (view:{post}:{viewer},
        // 7-day TTL). Seen discovery candidates are dropped outright; seen
        // in-network rows stay but score at the seenDamp fraction, so the
        // feed stops re-showing what the viewer already opened.
        Set<UUID> seen = seenPostIds(viewer, timelineItems, exploreItems);
        if (!seen.isEmpty()) {
            exploreItems = exploreItems.stream().filter(i -> !seen.contains(i.id())).toList();
        }

        // ── Stage 3: bulk signals + scoring ──
        Map<UUID, Long> affinity = affinityService.bulkFor(viewer, authorIds);
        Set<UUID> mutuals = mutualFollows(viewer, authorIds, followingSet);
        RankSignals signals = new RankSignals(viewer, affinity, mutuals, seen);

        List<Scored> scored = new ArrayList<>(
                timelineItems.size() + exploreItems.size());
        for (FeedItemResponse i : timelineItems) {
            String source = viewer.equals(i.authorId()) ? HomeFeedSources.SELF : HomeFeedSources.FOLLOWING;
            scored.add(ranking.score(i, source, signals, now, knobs));
        }
        for (FeedItemResponse i : exploreItems) {
            scored.add(ranking.score(i, HomeFeedSources.EXPLORE, signals, now, knobs));
        }

        scored.sort(Comparator.comparingDouble(Scored::score).reversed());

        // ── Stage 4: diversity re-rank, then final assembly ──
        List<FeedItemResponse> items = ranking.diversify(scored, knobs).stream()
                .map(s -> s.item().withRanking(s.source(), s.score()))
                .toList();

        return new RankedFeed(items, nextCursor);
    }

    /**
     * The chronological "Latest" page — the follow-graph timeline merged BY
     * TIME with the public-content discovery pool, so Latest shows strangers'
     * public posts exactly like the ranked tab does, just in strict
     * newest-first order (no scoring, no diversity pass — Latest promises
     * chronology).
     *
     * <p>Cursor contract: both sources window on {@code createdAt} strictly
     * below the cursor (timeline via {@code homeFeedAfter}, discovery via the
     * keyset ES variant), so the cursor of the MERGED page — its oldest
     * emitted row — re-enters both sources loss-free and duplicate-free.</p>
     *
     * <p>Discovery bypasses fanout, so the blocked-author filter must run
     * here explicitly; timeline rows keep the legacy behavior. Discovery
     * items are labeled {@code EXPLORE} so the UI shows its "Suggested for
     * you" chrome and inline Follow.</p>
     */
    public RankedFeed latestFeed(UUID viewer, int pageSize, Instant cursor) {
        boolean firstPage = cursor == null;
        List<FeedByUserEntity> rows = firstPage
                ? feedTimeline.homeFeed(viewer, pageSize)
                : feedTimeline.homeFeedAfter(viewer, cursor, pageSize);
        List<FeedItemResponse> timeline = hydrator.hydrateHomeFeed(rows);

        Set<UUID> followingSet = new HashSet<>(followingIdsCache.getFilteredFollowingIds(viewer));
        Set<UUID> seen = new HashSet<>();
        timeline.forEach(i -> seen.add(i.id()));

        List<UUID> discoveredIds = discoveryService
                .recentPublicPosts(viewer, pageSize * EXPLORE_POOL_MULT, cursor)
                .stream()
                .filter(d -> d.authorId() != null
                        && !d.authorId().equals(viewer)
                        && !followingSet.contains(d.authorId())
                        && !seen.contains(d.postId()))
                .map(ak.dev.nibras.app.post.search.service.PostDiscoveryService.DiscoveredPost::postId)
                .toList();
        List<FeedItemResponse> discovery = hydrator.hydrateByIds(discoveredIds);

        Set<UUID> discoveryAuthors = new LinkedHashSet<>();
        discovery.forEach(i -> { if (i.authorId() != null) discoveryAuthors.add(i.authorId()); });
        Set<UUID> blocked = blockedAmong(viewer, discoveryAuthors);
        if (!blocked.isEmpty()) {
            discovery = discovery.stream().filter(i -> !blocked.contains(i.authorId())).toList();
        }

        List<FeedItemResponse> merged = new ArrayList<>(timeline.size() + discovery.size());
        merged.addAll(timeline);
        for (FeedItemResponse i : discovery) merged.add(i.withRanking(HomeFeedSources.EXPLORE, 0.0));
        merged.sort(Comparator.comparing(FeedItemResponse::createdAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        if (merged.size() > pageSize) merged = new ArrayList<>(merged.subList(0, pageSize));

        Instant next = null;
        for (FeedItemResponse i : merged) { if (i.createdAt() != null) next = i.createdAt(); }
        return new RankedFeed(merged, next);
    }

    // ── Legacy array-shape compatibility ─────────────────────────────────────

    /**
     * Pre-ranking clients derive the next cursor from the LAST array
     * element's {@code createdAt}. In ranked order the last element is not
     * the oldest, which would make that derived cursor skip rows. Moving the
     * chronologically-oldest timeline item to the tail keeps those clients
     * paginating correctly at the cost of one item sitting out of rank
     * order — at the bottom of the page, where attention is lowest.
     */
    public static List<FeedItemResponse> pinOldestTimelineLast(List<FeedItemResponse> items) {
        int oldestIdx = -1;
        Instant oldest = null;
        for (int i = 0; i < items.size(); i++) {
            FeedItemResponse it = items.get(i);
            boolean timeline = HomeFeedSources.FOLLOWING.equals(it.source())
                            || HomeFeedSources.SELF.equals(it.source());
            if (!timeline || it.createdAt() == null) continue;
            if (oldest == null || it.createdAt().isBefore(oldest)) {
                oldest = it.createdAt();
                oldestIdx = i;
            }
        }
        if (oldestIdx < 0 || oldestIdx == items.size() - 1) return items;
        List<FeedItemResponse> out = new ArrayList<>(items);
        out.add(out.remove(oldestIdx));
        return out;
    }

    // ── Candidate helpers ────────────────────────────────────────────────────

    /**
     * Exploration slice — public content from authors the viewer does NOT
     * follow, so a feed acts like a social network's rather than a private
     * timeline. Two pools, blended:
     * <ol>
     *   <li>engagement-ranked recent reels ({@link ReelFeedService}) —
     *       the original interest-graph slice;</li>
     *   <li>the newest public posts of ANY type via the ES discovery pool
     *       ({@link ak.dev.nibras.app.post.search.service.PostDiscoveryService})
     *       — this is what puts strangers' ordinary posts in front of a
     *       viewer before they follow anyone.</li>
     * </ol>
     * Quota: normally {@value #EXPLORE_MIN}..{@value #EXPLORE_MAX} items,
     * but it EXPANDS to whatever part of the page the social graph left
     * unfilled — a cold-start viewer gets a full page of discovery, a
     * sparse-graph viewer gets a full page rather than two lonely rows.
     * Both pools drop self / followed authors / rows already on the page;
     * the block filter and the EXPLORE score-damp run downstream.
     */
    private List<FeedItemResponse> exploreItems(UUID viewer, int pageSize,
                                                Set<UUID> followingSet,
                                                List<FeedItemResponse> timelineItems) {
        int normal = Math.min(EXPLORE_MAX, Math.max(EXPLORE_MIN, pageSize / 4));
        int quota = Math.max(normal, pageSize - timelineItems.size());
        try {
            Set<UUID> seen = new HashSet<>();
            timelineItems.forEach(i -> seen.add(i.id()));

            List<FeedItemResponse> out = new ArrayList<>(quota);

            List<ReelsByDayEntity> reelPool = reelFeedService.forYouReels(viewer, quota * EXPLORE_POOL_MULT)
                    .stream()
                    .filter(r -> r.getAuthorId() != null
                            && !r.getAuthorId().equals(viewer)
                            && !followingSet.contains(r.getAuthorId())
                            && !seen.contains(r.getPostId()))
                    .toList();
            for (FeedItemResponse i : hydrator.hydrateReels(reelPool)) {
                if (out.size() >= quota) break;
                if (seen.add(i.id())) out.add(i);
            }

            if (out.size() < quota) {
                List<UUID> discovered = discoveryService
                        .recentPublicPosts(viewer, quota * EXPLORE_POOL_MULT)
                        .stream()
                        .filter(d -> d.authorId() != null
                                && !d.authorId().equals(viewer)
                                && !followingSet.contains(d.authorId())
                                && !seen.contains(d.postId()))
                        .map(ak.dev.nibras.app.post.search.service.PostDiscoveryService.DiscoveredPost::postId)
                        .toList();
                for (FeedItemResponse i : hydrator.hydrateByIds(discovered)) {
                    if (out.size() >= quota) break;
                    if (seen.add(i.id())) out.add(i);
                }
            }
            return out;
        } catch (Exception e) {
            log.debug("[HOME-FEED] explore slice unavailable: {}", e.getMessage());
            return List.of();
        }
    }

    private Set<UUID> blockedAmong(UUID viewer, Set<UUID> candidateIds) {
        if (candidateIds.isEmpty()) return Set.of();
        try {
            return new HashSet<>(blockRepo.findBlockedAmong(viewer, candidateIds));
        } catch (Exception e) {
            log.debug("[HOME-FEED] block filter unavailable: {}", e.getMessage());
            return Set.of();
        }
    }

    /**
     * Post ids the viewer already opened, resolved in one Redis MGET against
     * the {@link CassandraViewService} dedupe keys (view:{post}:{viewer}).
     * Fail-open: an unavailable Redis simply means no seen suppression.
     */
    @SafeVarargs
    private Set<UUID> seenPostIds(UUID viewer, List<FeedItemResponse>... groups) {
        List<UUID> ids = new ArrayList<>();
        for (List<FeedItemResponse> g : groups) {
            for (FeedItemResponse i : g) {
                if (i.id() != null) ids.add(i.id());
            }
        }
        if (ids.isEmpty()) return Set.of();
        try {
            List<String> keys = ids.stream()
                    .map(id -> "view:" + id + ":" + viewer).toList();
            List<String> vals = redis.opsForValue().multiGet(keys);
            Set<UUID> seen = new HashSet<>();
            if (vals != null) {
                for (int n = 0; n < ids.size(); n++) {
                    if (vals.get(n) != null) seen.add(ids.get(n));
                }
            }
            return seen;
        } catch (Exception e) {
            log.debug("[HOME-FEED] seen lookup unavailable: {}", e.getMessage());
            return Set.of();
        }
    }

    /** Mutual = the author follows the viewer AND the viewer follows the author. */
    private Set<UUID> mutualFollows(UUID viewer, Set<UUID> authorIds, Set<UUID> followingSet) {
        if (authorIds.isEmpty()) return Set.of();
        try {
            Set<UUID> followsMe = new HashSet<>(followRepo.findFollowerIdsAmong(viewer, authorIds));
            followsMe.retainAll(followingSet);
            return followsMe;
        } catch (Exception e) {
            log.debug("[HOME-FEED] mutual-follow lookup unavailable: {}", e.getMessage());
            return Set.of();
        }
    }

    private static <T> List<T> joinOrEmpty(CompletableFuture<List<T>> future, String label) {
        try {
            return future.join();
        } catch (Exception e) {
            log.warn("[HOME-FEED] {} candidate source failed: {}", label, e.getMessage());
            return List.of();
        }
    }
}
