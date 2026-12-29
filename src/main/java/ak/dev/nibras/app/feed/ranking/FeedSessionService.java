package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.Candidate.Category;
import ak.dev.nibras.app.feed.core.FeedComposer.SessionState;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Per-feed-session state and the viewer's seen set, in Redis (spec §22.3):
 *
 * <ul>
 *   <li>{@code feed:fy:{userId}:{sessionId}} — what this session already delivered, headline counts per actor,
 *       slot counters: this is what makes "one story per post per feed session", the friend-activity slot budget and
 *       the per-actor cap hold ACROSS pages;</li>
 *   <li>{@code seen:{userId}} — ZSET of posts the viewer actually saw (qualified impressions), score = last seen;
 *       30 days; resurfacing is only allowed on new social activity, at most once per 24 h;</li>
 *   <li>{@code delivered:{userId}} — weaker: posts that were served (maybe never scrolled to).</li>
 * </ul>
 * Everything fails soft: with Redis down the feed still works, it just forgets within-session state.
 */
@Slf4j
@Service
public class FeedSessionService {

    /** JSON form of {@link SessionState}. */
    record Stored(Set<String> posts, Map<String, Integer> actors, Map<String, Integer> categories,
                  int delivered, int friendStories, int friendRun, String lastAuthor, int authorRun,
                  int sinceReelsUnit, List<Integer> topics, List<String> formats) { }

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final FeedProperties props;

    public FeedSessionService(StringRedisTemplate redis, ObjectMapper mapper, FeedProperties props) {
        this.redis = redis; this.mapper = mapper; this.props = props;
    }

    public static String newSessionId() { return "fs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20); }

    private String key(UUID user, String session) { return "feed:fy:" + user + ":" + session; }

    public SessionState load(UUID user, String session) {
        SessionState st = new SessionState();
        if (session == null) return st;
        try {
            String json = redis.opsForValue().get(key(user, session));
            if (json == null) return st;
            Stored s = mapper.readValue(json, Stored.class);
            s.posts().forEach(p -> st.deliveredPosts.add(UUID.fromString(p)));
            s.actors().forEach((k, v) -> st.actorHeadlines.put(UUID.fromString(k), v));
            s.categories().forEach((k, v) -> st.categoryCounts.put(Category.valueOf(k), v));
            st.delivered = s.delivered(); st.friendStories = s.friendStories(); st.friendRun = s.friendRun();
            st.lastAuthor = s.lastAuthor() == null ? null : UUID.fromString(s.lastAuthor());
            st.authorRun = s.authorRun(); st.sinceReelsUnit = s.sinceReelsUnit();
            if (s.topics() != null) st.recentTopics.addAll(s.topics());
            if (s.formats() != null) st.recentFormats.addAll(s.formats());
        } catch (Exception e) {
            log.debug("[FEED-SESSION] load skipped: {}", e.getMessage());
        }
        return st;
    }

    public void save(UUID user, String session, SessionState st) {
        if (session == null) return;
        try {
            Map<String, Integer> actors = new HashMap<>();
            st.actorHeadlines.forEach((k, v) -> actors.put(k.toString(), v));
            Map<String, Integer> cats = new HashMap<>();
            st.categoryCounts.forEach((k, v) -> cats.put(k.name(), v));
            Set<String> posts = new HashSet<>();
            st.deliveredPosts.forEach(p -> posts.add(p.toString()));
            Stored s = new Stored(posts, actors, cats, st.delivered, st.friendStories, st.friendRun,
                    st.lastAuthor == null ? null : st.lastAuthor.toString(), st.authorRun, st.sinceReelsUnit,
                    new ArrayList<>(st.recentTopics), new ArrayList<>(st.recentFormats));
            redis.opsForValue().set(key(user, session), mapper.writeValueAsString(s),
                    Duration.ofMinutes(props.getSession().getSessionTtlMinutes()));
        } catch (Exception e) {
            log.debug("[FEED-SESSION] save skipped: {}", e.getMessage());
        }
    }

    // ── seen / delivered ─────────────────────────────────────────────────────

    /** Last-seen time per post for the ids the viewer has really seen (qualified impressions / opened). */
    public Map<UUID, Instant> seenAt(UUID user, Collection<UUID> ids) { return scores("seen:" + user, ids); }

    public Map<UUID, Instant> deliveredAt(UUID user, Collection<UUID> ids) { return scores("delivered:" + user, ids); }

    private Map<UUID, Instant> scores(String key, Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, Instant> out = new HashMap<>();
        try {
            List<UUID> list = new ArrayList<>(ids);
            List<Object> res = redis.executePipelined((org.springframework.data.redis.core.RedisCallback<Object>) c -> {
                for (UUID id : list) c.zSetCommands().zScore(key.getBytes(), id.toString().getBytes());
                return null;
            });
            for (int i = 0; i < list.size(); i++) {
                Object v = res.get(i);
                if (v instanceof Number n) out.put(list.get(i), Instant.ofEpochMilli(n.longValue()));
            }
        } catch (Exception e) {
            log.debug("[FEED-SESSION] seen lookup unavailable: {}", e.getMessage());
        }
        return out;
    }

    public void markSeen(UUID user, UUID postId, Instant at) { mark("seen:" + user, postId, at, props.getSession().getSeenTtlDays()); }

    public void markDelivered(UUID user, Collection<UUID> postIds) {
        for (UUID id : postIds) mark("delivered:" + user, id, Instant.now(), 7);
    }

    private void mark(String key, UUID postId, Instant at, int ttlDays) {
        try {
            redis.opsForZSet().add(key, postId.toString(), at.toEpochMilli());
            Long size = redis.opsForZSet().zCard(key);
            int cap = props.getSession().getSeenMaxPerUser();
            if (size != null && size > cap) redis.opsForZSet().removeRange(key, 0, size - cap - 1);
            redis.expire(key, Duration.ofDays(ttlDays));
        } catch (Exception e) {
            log.debug("[FEED-SESSION] mark skipped: {}", e.getMessage());
        }
    }

    /** Resurfacing limit (§3.7): once per 24 h per post and viewer. @return true when this call won the right to resurface. */
    public boolean tryResurface(UUID user, UUID postId) {
        try {
            Boolean ok = redis.opsForValue().setIfAbsent("resurfaced:" + user + ":" + postId, "1", Duration.ofHours(
                    props.getSocial().getResurfaceCooldownHours()));
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            return false;   // fail closed: no resurfacing without the limiter
        }
    }

    public boolean wouldResurface(UUID user, UUID postId) {
        try { return !Boolean.TRUE.equals(redis.hasKey("resurfaced:" + user + ":" + postId)); }
        catch (Exception e) { return false; }
    }

    // ── qualified-impression counters ────────────────────────────────────────

    public void countQualifiedImpression(UUID postId) {
        try { redis.opsForValue().increment("post:" + postId + ":qimp"); } catch (Exception ignored) { }
    }

    public Map<UUID, Long> qualifiedImpressions(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, Long> out = new HashMap<>();
        try {
            List<UUID> list = new ArrayList<>(ids);
            List<String> vals = redis.opsForValue().multiGet(list.stream().map(i -> "post:" + i + ":qimp").toList());
            for (int i = 0; vals != null && i < list.size(); i++) {
                if (vals.get(i) != null) out.put(list.get(i), Long.parseLong(vals.get(i)));
            }
        } catch (Exception e) {
            log.debug("[FEED-SESSION] qimp unavailable: {}", e.getMessage());
        }
        return out;
    }
}
