package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.core.ReelModels.ReelSession;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Per-viewer Reels session state in Redis (spec §14.7, §22.3).
 *
 * <p>{@code reels:session:{userId}:{sessionId}} is a hash whose fields are written by different actors, so the
 * request path (sequencing state, {@code seq}) and the event path (interest vector, counters) never overwrite
 * each other: {@code seq} — what was just served; {@code interest} — the session embedding (EMA over topics);
 * {@code strong}, {@code views}, {@code completions} — counters; {@code first}/{@code last} — activity times.
 * The next batch is cached under {@code reels:next_batch:{userId}:{sessionId}}.</p>
 *
 * <p>The interest vector is updated read-modify-write by the event consumer; concurrent events for ONE viewer
 * are rare (a client sends its events in order) and a lost update only costs one signal, never correctness.</p>
 * Every call is fail-soft: Redis down means a stateless (cold) session, never an error.
 */
@Slf4j
@Component
public class ReelSessionStore {

    /** JSON form of {@link ReelSession}. */
    public static class Seq {
        public List<String> creators = new ArrayList<>();
        public List<Integer> topics = new ArrayList<>();
        public List<Boolean> longs = new ArrayList<>();
        public List<String> served = new ArrayList<>();
        public List<String> dups = new ArrayList<>();
        public List<String> clusters = new ArrayList<>();
        public int sinceFriend, sinceExploration, position;
        public boolean engaged, started;
    }

    /** The cached next batch: ids + why, and the sequencing state AFTER it so serving it continues cleanly. */
    public static class NextBatch {
        public List<String> ids = new ArrayList<>();
        public Map<String, List<String>> reasons = new HashMap<>();
        public Seq seq;
        public long strongAtCompute;
        public long computedAt;
    }

    private static final TypeReference<Map<Integer, Double>> INTEREST = new TypeReference<>() { };

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final ak.dev.nibras.app.feed.config.FeedProperties props;

    public ReelSessionStore(StringRedisTemplate redis, ObjectMapper mapper, ak.dev.nibras.app.feed.config.FeedProperties props) {
        this.redis = redis; this.mapper = mapper; this.props = props;
    }

    public static String key(UUID user, String session) { return "reels:session:" + user + ":" + session; }
    public static String nextKey(UUID user, String session) { return "reels:next_batch:" + user + ":" + session; }

    private Duration ttl() { return Duration.ofMinutes(Math.max(5, props.getSession().getSessionTtlMinutes())); }

    // ── sequencing state ─────────────────────────────────────────────────────

    public ReelSession loadSeq(UUID user, String session) {
        ReelSession s = new ReelSession();
        try {
            Object raw = redis.opsForHash().get(key(user, session), "seq");
            if (raw == null) return s;
            Seq q = mapper.readValue(raw.toString(), Seq.class);
            apply(q, s);
        } catch (Exception e) {
            log.debug("[REELS] session read skipped: {}", e.getMessage());
        }
        return s;
    }

    public void saveSeq(UUID user, String session, ReelSession s) {
        try {
            redis.opsForHash().put(key(user, session), "seq", mapper.writeValueAsString(snapshot(s)));
            touch(user, session);
        } catch (Exception e) {
            log.debug("[REELS] session write skipped: {}", e.getMessage());
        }
    }

    public static Seq snapshot(ReelSession s) {
        Seq q = new Seq();
        s.recentCreators.forEach(c -> q.creators.add(c == null ? "" : c.toString()));
        q.topics.addAll(s.recentTopics);
        q.longs.addAll(s.recentLong);
        s.served.forEach(u -> q.served.add(u.toString()));
        q.dups.addAll(s.servedDup);
        q.clusters.addAll(s.servedClusters);
        q.sinceFriend = s.sinceFriend; q.sinceExploration = s.sinceExploration; q.position = s.position;
        q.engaged = s.engaged; q.started = s.sessionStarted;
        return q;
    }

    public static void apply(Seq q, ReelSession s) {
        for (String c : q.creators) s.recentCreators.add(c == null || c.isEmpty() ? null : UUID.fromString(c));
        s.recentTopics.addAll(q.topics);
        s.recentLong.addAll(q.longs);
        for (String u : q.served) s.served.add(UUID.fromString(u));
        s.servedDup.addAll(q.dups);
        s.servedClusters.addAll(q.clusters);
        s.sinceFriend = q.sinceFriend; s.sinceExploration = q.sinceExploration; s.position = q.position;
        s.engaged = q.engaged; s.sessionStarted = q.started;
    }

    // ── interest vector (session embedding) ──────────────────────────────────

    public Map<Integer, Double> interest(UUID user, String session) {
        try {
            Object raw = redis.opsForHash().get(key(user, session), "interest");
            if (raw == null) return new HashMap<>();
            return new HashMap<>(mapper.readValue(raw.toString(), INTEREST));
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    public void saveInterest(UUID user, String session, Map<Integer, Double> vector) {
        try {
            redis.opsForHash().put(key(user, session), "interest", mapper.writeValueAsString(vector));
            touch(user, session);
        } catch (Exception e) {
            log.debug("[REELS] interest write skipped: {}", e.getMessage());
        }
    }

    // ── counters ─────────────────────────────────────────────────────────────

    public long incr(UUID user, String session, String field) {
        try {
            Long n = redis.opsForHash().increment(key(user, session), field, 1);
            touch(user, session);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return 0;
        }
    }

    public long counter(UUID user, String session, String field) {
        try {
            Object v = redis.opsForHash().get(key(user, session), field);
            return v == null ? 0 : Long.parseLong(v.toString());
        } catch (Exception e) {
            return 0;
        }
    }

    public void setEngaged(UUID user, String session, boolean engaged) {
        try {
            Object raw = redis.opsForHash().get(key(user, session), "seq");
            Seq q = raw == null ? new Seq() : mapper.readValue(raw.toString(), Seq.class);
            if (q.engaged == engaged) return;
            q.engaged = engaged;
            redis.opsForHash().put(key(user, session), "seq", mapper.writeValueAsString(q));
        } catch (Exception ignored) { /* best effort */ }
    }

    /**
     * Records how the last Reel went (C complete, R replay, P partial, S skip) and returns whether the viewer is
     * clearly engaged — ≥3 completions/replays among the last 5 — which loosens the topic-run cap (§14.9).
     */
    public boolean pushOutcome(UUID user, String session, char outcome) {
        try {
            String k = key(user, session);
            Object raw = redis.opsForHash().get(k, "recent");
            String recent = (raw == null ? "" : raw.toString()) + outcome;
            if (recent.length() > 5) recent = recent.substring(recent.length() - 5);
            redis.opsForHash().put(k, "recent", recent);
            long good = recent.chars().filter(c -> c == 'C' || c == 'R').count();
            boolean engaged = good >= 3;
            setEngaged(user, session, engaged);
            return engaged;
        } catch (Exception e) {
            return false;
        }
    }

    private void touch(UUID user, String session) {
        try {
            String k = key(user, session);
            redis.opsForHash().putIfAbsent(k, "first", String.valueOf(Instant.now().toEpochMilli()));
            redis.opsForHash().put(k, "last", String.valueOf(Instant.now().toEpochMilli()));
            redis.expire(k, ttl());
        } catch (Exception ignored) { /* best effort */ }
    }

    // ── next-batch cache ─────────────────────────────────────────────────────

    public void cacheNext(UUID user, String session, NextBatch nb) {
        try {
            redis.opsForValue().set(nextKey(user, session), mapper.writeValueAsString(nb),
                    Duration.ofSeconds(props.getReels().getNextBatchCacheSeconds()));
        } catch (Exception e) {
            log.debug("[REELS] next-batch cache skipped: {}", e.getMessage());
        }
    }

    /** Reads and removes the cached batch (single use). */
    public Optional<NextBatch> takeNext(UUID user, String session) {
        try {
            String k = nextKey(user, session);
            String raw = redis.opsForValue().get(k);
            if (raw == null) return Optional.empty();
            redis.delete(k);
            return Optional.of(mapper.readValue(raw, NextBatch.class));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public void end(UUID user, String session) {
        try { redis.delete(List.of(key(user, session), nextKey(user, session))); } catch (Exception ignored) { /* best effort */ }
    }
}
