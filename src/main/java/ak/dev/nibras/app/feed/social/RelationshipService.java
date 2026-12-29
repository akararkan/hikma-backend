package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.common.service.FollowingIdsCache;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.FeedMath;
import ak.dev.nibras.app.feed.core.RelationshipTier;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.store.ProfileVisitStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import ak.dev.nibras.app.user.repository.CloseFriendsRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * Relationship tier and strength between a viewer and other people (spec §3.1–§3.2).
 *
 * <p>Tier comes from the live follow graph (and the viewer's close-friends list). Strength is
 * {@link FeedMath#relStrength}: mutual follow, decayed interactions both ways, shared topic
 * communities and mutual connections. Interactions come from {@code social_activity} with a
 * true 30-day half-life; until that table has history, the lifetime author-affinity counter is
 * blended in at a lower weight so existing communities do not start from zero.</p>
 *
 * <p>Strength is cached per viewer in {@code user_relationship_scores} and refreshed
 * asynchronously ("refreshed asynchronously", §3.2); the viewer's top-K actors are kept in the
 * Redis ZSET {@code viewer:{id}:top_actors} for one hour (§22.3).</p>
 */
@Slf4j
@Service
public class RelationshipService {

    private static final Duration TOP_ACTORS_TTL = Duration.ofHours(1);
    private static final Duration SCORE_FRESH_FOR = Duration.ofHours(6);

    private final FeedProperties props;
    private final FollowingIdsCache followingCache;
    private final UserFollowRepository followRepo;
    private final CloseFriendsRepository closeFriendsRepo;
    private final AuthorAffinityService affinity;
    private final SocialActivityStore activityStore;
    private final NamedParameterJdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final ThreadPoolTaskExecutor taskExecutor;
    private final ProfileVisitStore visitStore;

    public RelationshipService(FeedProperties props, FollowingIdsCache followingCache, UserFollowRepository followRepo,
                               CloseFriendsRepository closeFriendsRepo, AuthorAffinityService affinity,
                               SocialActivityStore activityStore, NamedParameterJdbcTemplate jdbc,
                               StringRedisTemplate redis, ThreadPoolTaskExecutor taskExecutor, ProfileVisitStore visitStore) {
        this.props = props; this.followingCache = followingCache; this.followRepo = followRepo;
        this.closeFriendsRepo = closeFriendsRepo; this.affinity = affinity; this.activityStore = activityStore;
        this.jdbc = jdbc; this.redis = redis; this.taskExecutor = taskExecutor; this.visitStore = visitStore;
    }

    /** The viewer's follow state, loaded once per request and handed to every later lookup. */
    public record Graph(UUID viewer, Set<UUID> following, Set<UUID> closeFriends) {
        public boolean follows(UUID id) { return following.contains(id); }
    }

    public Graph graphOf(UUID viewer) {
        Set<UUID> following = new HashSet<>(followingCache.getFilteredFollowingIds(viewer));
        Set<UUID> close;
        try { close = closeFriendsRepo.findFriendIds(viewer); } catch (Exception e) { close = Set.of(); }
        return new Graph(viewer, following, close);
    }

    /**
     * Resolve actors for a viewer. People with no relationship are omitted — they can never be
     * social-context actors (§3.1 "Everyone else: no"). The viewer themselves is omitted too (§3.1).
     */
    public Map<UUID, Actor> resolve(Graph g, Collection<UUID> actorIds) {
        if (actorIds == null || actorIds.isEmpty()) return Map.of();
        Set<UUID> ids = new LinkedHashSet<>(actorIds);
        ids.remove(g.viewer());
        if (ids.isEmpty()) return Map.of();

        Set<UUID> followsViewer;
        try { followsViewer = new HashSet<>(followRepo.findFollowerIdsAmong(g.viewer(), ids)); }
        catch (Exception e) { followsViewer = Set.of(); }

        Map<UUID, RelationshipTier> tiers = new LinkedHashMap<>();
        for (UUID a : ids) {
            RelationshipTier t = RelationshipTier.of(g.follows(a), followsViewer.contains(a), g.closeFriends().contains(a));
            if (t != RelationshipTier.NONE) tiers.put(a, t);
        }
        if (tiers.isEmpty()) return Map.of();

        Map<UUID, Double> strengths = strengths(g, tiers.keySet(), followsViewer);
        Map<UUID, Actor> out = new LinkedHashMap<>();
        for (var e : tiers.entrySet()) {
            UUID a = e.getKey();
            RelationshipTier t = e.getValue();
            out.put(a, new Actor(a, null, null, t, strengths.getOrDefault(a, 0.3),
                    g.follows(a), followsViewer.contains(a)));
        }
        return out;
    }

    /** The viewer's strongest {@code k} actors — who to read recent activity from (§8). */
    public List<UUID> topActors(Graph g, int k) {
        String key = "viewer:" + g.viewer() + ":top_actors";
        try {
            Set<String> cached = redis.opsForZSet().reverseRange(key, 0, k - 1);
            if (cached != null && !cached.isEmpty()) {
                List<UUID> ids = new ArrayList<>(cached.size());
                for (String s : cached) ids.add(UUID.fromString(s));
                return ids;
            }
        } catch (Exception e) { log.debug("[REL] top-actors cache unavailable: {}", e.getMessage()); }

        // Everyone the viewer follows, plus a bounded slice of followers (tier 0.4).
        Set<UUID> pool = new LinkedHashSet<>(g.following());
        pool.addAll(g.closeFriends());
        Map<UUID, Actor> resolved = resolve(g, pool);
        List<Actor> sorted = new ArrayList<>(resolved.values());
        sorted.sort(Comparator.comparingDouble((Actor a) -> a.strength() * a.tier().weight(props.getSocial())).reversed());
        List<UUID> top = new ArrayList<>(Math.min(k, sorted.size()));
        for (int i = 0; i < Math.min(k, sorted.size()); i++) top.add(sorted.get(i).id());
        try {
            for (Actor a : sorted.subList(0, Math.min(sorted.size(), Math.max(k, 200)))) {
                redis.opsForZSet().add(key, a.id().toString(), a.strength() * a.tier().weight(props.getSocial()));
            }
            redis.expire(key, TOP_ACTORS_TTL);
        } catch (Exception e) { log.debug("[REL] top-actors cache write skipped: {}", e.getMessage()); }
        return top;
    }

    public void invalidate(UUID viewer) {
        try { redis.delete("viewer:" + viewer + ":top_actors"); } catch (Exception ignored) { }
    }

    // ── strength ─────────────────────────────────────────────────────────────

    private Map<UUID, Double> strengths(Graph g, Collection<UUID> actors, Set<UUID> followsViewer) {
        Map<UUID, Double> out = new HashMap<>();
        Instant now = Instant.now();
        Instant fresh = now.minus(SCORE_FRESH_FOR);
        List<UUID> stale = new ArrayList<>();

        jdbc.query("SELECT actor_id, strength, updated_at FROM user_relationship_scores WHERE viewer_id = :v AND actor_id = ANY(:a)",
                new MapSqlParameterSource("v", g.viewer()).addValue("a", uuids(actors)), rs -> {
                    UUID a = UUID.fromString(rs.getString("actor_id"));
                    out.put(a, rs.getDouble("strength"));
                    java.time.LocalDateTime u = rs.getObject("updated_at", java.time.LocalDateTime.class);
                    if (u == null || u.toInstant(ZoneOffset.UTC).isBefore(fresh)) stale.add(a);
                });
        List<UUID> missing = actors.stream().filter(a -> !out.containsKey(a)).toList();

        // Missing rows are computed now (the viewer needs a number); stale ones refresh in the background.
        if (!missing.isEmpty()) out.putAll(compute(g, missing, followsViewer, now, true));
        if (!stale.isEmpty()) {
            List<UUID> copy = List.copyOf(stale);
            taskExecutor.execute(() -> {
                try { compute(g, copy, followsViewer, Instant.now(), true); }
                catch (Exception e) { log.debug("[REL] async refresh failed: {}", e.getMessage()); }
            });
        }
        return out;
    }

    /** Computes and persists RelStrength for the given actors. */
    Map<UUID, Double> compute(Graph g, Collection<UUID> actors, Set<UUID> followsViewer, Instant now, boolean persist) {
        FeedProperties.Social p = props.getSocial();
        Map<UUID, double[]> decayed = activityStore.decayedInteractions(g.viewer(), actors, now, p.getInteractionHalfLifeDays());
        Map<UUID, Long> lifetime = affinity.bulkFor(g.viewer(), actors);
        Map<UUID, Integer> communities = sharedCommunities(g.viewer(), actors);
        Map<UUID, Integer> mutualConns = mutualConnections(g.viewer(), actors);
        Map<UUID, Double> visits = recentVisits(g.viewer(), actors);

        Map<UUID, Double> out = new HashMap<>();
        for (UUID a : actors) {
            double[] d = decayed.getOrDefault(a, new double[]{0, 0});
            double outI = d[0] + 0.5 * Math.max(0, lifetime.getOrDefault(a, 0L));   // bootstrap from lifetime affinity
            double inI = d[1];
            boolean mutual = g.follows(a) && followsViewer.contains(a);
            double s = FeedMath.relStrength(p, mutual, outI, inI, visits.getOrDefault(a, 0.0),
                    Math.min(1.0, communities.getOrDefault(a, 0) / 5.0),
                    Math.min(1.0, Math.log1p(mutualConns.getOrDefault(a, 0)) / Math.log1p(20)));
            out.put(a, s);
        }
        if (persist && !out.isEmpty()) persist(g, out, followsViewer);
        return out;
    }

    private void persist(Graph g, Map<UUID, Double> strengths, Set<UUID> followsViewer) {
        try {
            var batch = strengths.entrySet().stream().map(e -> {
                RelationshipTier t = RelationshipTier.of(g.follows(e.getKey()), followsViewer.contains(e.getKey()),
                        g.closeFriends().contains(e.getKey()));
                return new MapSqlParameterSource("v", g.viewer()).addValue("a", e.getKey())
                        .addValue("t", t.name()).addValue("s", e.getValue())
                        .addValue("now", java.time.LocalDateTime.now(ZoneOffset.UTC));
            }).toArray(MapSqlParameterSource[]::new);
            jdbc.batchUpdate("""
                    INSERT INTO user_relationship_scores (viewer_id, actor_id, tier, strength, updated_at)
                    VALUES (:v, :a, :t, :s, :now)
                    ON CONFLICT (viewer_id, actor_id) DO UPDATE SET tier = :t, strength = :s, updated_at = :now
                    """, batch);
        } catch (Exception e) { log.debug("[REL] persist skipped: {}", e.getMessage()); }
    }

    /** Private visit counts (last 30 days); a missing table / DB hiccup just means "no visit signal". */
    private Map<UUID, Double> recentVisits(UUID viewer, Collection<UUID> actors) {
        try { return visitStore.recent(viewer, actors, ProfileVisitStore.RETENTION_DAYS); }
        catch (Exception e) { log.debug("[REL] visits unavailable: {}", e.getMessage()); return Map.of(); }
    }

    private Map<UUID, Integer> sharedCommunities(UUID viewer, Collection<UUID> actors) {
        Map<UUID, Integer> out = new HashMap<>();
        jdbc.query("""
                SELECT b.user_id AS actor, COUNT(*) AS n FROM topic_follows a
                  JOIN topic_follows b ON b.topic_id = a.topic_id
                 WHERE a.user_id = :v AND b.user_id = ANY(:ids) GROUP BY b.user_id
                """, new MapSqlParameterSource("v", viewer).addValue("ids", uuids(actors)),
                rs -> { out.put(UUID.fromString(rs.getString("actor")), rs.getInt("n")); });
        return out;
    }

    private Map<UUID, Integer> mutualConnections(UUID viewer, Collection<UUID> actors) {
        Map<UUID, Integer> out = new HashMap<>();
        jdbc.query("""
                SELECT f2.follower_id AS actor, COUNT(*) AS n FROM user_follows f1
                  JOIN user_follows f2 ON f2.following_id = f1.following_id
                 WHERE f1.follower_id = :v AND f2.follower_id = ANY(:ids) GROUP BY f2.follower_id
                """, new MapSqlParameterSource("v", viewer).addValue("ids", uuids(actors)),
                rs -> { out.put(UUID.fromString(rs.getString("actor")), rs.getInt("n")); });
        return out;
    }
}
