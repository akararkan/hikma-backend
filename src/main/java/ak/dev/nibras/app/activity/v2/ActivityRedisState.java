package ak.dev.nibras.app.activity.v2;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The small Redis pieces of Your Activity v2, in the house pattern ({@code setIfAbsent} with a TTL):
 * the 60 s hub-count cache, "already removed" markers (so a repeated remove answers 204 and an unknown id 404),
 * the per-event de-duplication key and the retention job's lock. Keys hold ids only, never a term or text.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ActivityRedisState {

    static final Duration SUMMARY_TTL = Duration.ofSeconds(60);
    static final Duration REMOVED_TTL = Duration.ofDays(7);
    static final Duration EVENT_TTL   = Duration.ofSeconds(86_400);

    /** Order of the cached counts; the hub's keys. */
    static final List<String> COUNT_KEYS = List.of("reels", "posts", "likes", "comments", "saves", "searches");

    private final StringRedisTemplate redis;

    // ── hub counts ───────────────────────────────────────────────────────────

    static String summaryKey(UUID userId) { return "activity:v2:summary:" + userId; }

    public Optional<Map<String, Long>> cachedCounts(UUID userId) {
        try {
            String v = redis.opsForValue().get(summaryKey(userId));
            if (v == null) return Optional.empty();
            String[] parts = v.split(",");
            if (parts.length != COUNT_KEYS.size()) return Optional.empty();
            Map<String, Long> out = new LinkedHashMap<>();
            for (int i = 0; i < parts.length; i++) out.put(COUNT_KEYS.get(i), Long.parseLong(parts[i]));
            return Optional.of(out);
        } catch (Exception e) {
            log.debug("[ACTIVITY] summary cache read skipped: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void cacheCounts(UUID userId, Map<String, Long> counts) {
        StringBuilder sb = new StringBuilder();
        for (String k : COUNT_KEYS) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(counts.getOrDefault(k, 0L));
        }
        try {
            redis.opsForValue().set(summaryKey(userId), sb.toString(), SUMMARY_TTL);
        } catch (Exception e) {
            log.debug("[ACTIVITY] summary cache write skipped: {}", e.getClass().getSimpleName());
        }
    }

    /** Any removal and any settings change drops the user's count cache. */
    public void evictCounts(UUID userId) {
        try {
            redis.delete(summaryKey(userId));
        } catch (Exception e) {
            log.debug("[ACTIVITY] summary cache evict skipped: {}", e.getClass().getSimpleName());
        }
    }

    // ── manage tab counts (docs/activity-manage/): posts, comments, likes; 60 s, evicted by every bulk action ──

    static final List<String> MANAGE_KEYS = List.of("posts", "comments", "likes");

    static String manageSummaryKey(UUID userId) { return "activity:v2:manage:summary:" + userId; }

    public Optional<Map<String, Long>> cachedManageCounts(UUID userId) {
        try {
            String v = redis.opsForValue().get(manageSummaryKey(userId));
            if (v == null) return Optional.empty();
            String[] parts = v.split(",");
            if (parts.length != MANAGE_KEYS.size()) return Optional.empty();
            Map<String, Long> out = new LinkedHashMap<>();
            for (int i = 0; i < parts.length; i++) out.put(MANAGE_KEYS.get(i), Long.parseLong(parts[i]));
            return Optional.of(out);
        } catch (Exception e) {
            log.debug("[ACTIVITY] manage summary cache read skipped: {}", e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    public void cacheManageCounts(UUID userId, Map<String, Long> counts) {
        StringBuilder sb = new StringBuilder();
        for (String k : MANAGE_KEYS) {
            if (!sb.isEmpty()) sb.append(',');
            sb.append(counts.getOrDefault(k, 0L));
        }
        try {
            redis.opsForValue().set(manageSummaryKey(userId), sb.toString(), SUMMARY_TTL);
        } catch (Exception e) {
            log.debug("[ACTIVITY] manage summary cache write skipped: {}", e.getClass().getSimpleName());
        }
    }

    public void evictManageCounts(UUID userId) {
        try {
            redis.delete(manageSummaryKey(userId));
        } catch (Exception e) {
            log.debug("[ACTIVITY] manage summary cache evict skipped: {}", e.getClass().getSimpleName());
        }
    }

    // ── removed markers ──────────────────────────────────────────────────────

    static String removedKey(UUID userId, ActivityCategory c, String id) {
        return "activity:v2:removed:" + userId + ":" + c.key() + ":" + id;
    }

    public void markRemoved(UUID userId, ActivityCategory c, String id) {
        try {
            redis.opsForValue().set(removedKey(userId, c, id), "1", REMOVED_TTL);
        } catch (Exception e) {
            log.debug("[ACTIVITY] removed marker skipped: {}", e.getClass().getSimpleName());
        }
    }

    public boolean wasRemoved(UUID userId, ActivityCategory c, String id) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(removedKey(userId, c, id)));
        } catch (Exception e) {
            return false;
        }
    }

    // ── event de-duplication ────────────────────────────────────────────────

    static String eventKey(UUID userId, UUID eventId) { return "activity:v2:evt:" + userId + ":" + eventId; }

    /**
     * {@code SET key 1 NX EX 86400}. @return true the first time this event id is seen. Fails open (true) when Redis is
     * unreachable: a lost history row is worse than a rare double count.
     */
    public boolean claimEvent(UUID userId, UUID eventId) {
        try {
            Boolean fresh = redis.opsForValue().setIfAbsent(eventKey(userId, eventId), "1", EVENT_TTL);
            return fresh == null || fresh;
        } catch (Exception e) {
            log.debug("[ACTIVITY] event dedupe unavailable: {}", e.getClass().getSimpleName());
            return true;
        }
    }

    /** The write failed after the claim: free the id so the client's retry is recorded. */
    public void releaseEvent(UUID userId, UUID eventId) {
        try {
            redis.delete(eventKey(userId, eventId));
        } catch (Exception ignored) { /* the key expires on its own */ }
    }

    // ── job lock ─────────────────────────────────────────────────────────────

    /** @return the lock token, or null when another instance holds it or Redis is unreachable (the job then skips). */
    public String tryLock(String name, Duration ttl) {
        String token = UUID.randomUUID().toString();
        try {
            Boolean ok = redis.opsForValue().setIfAbsent("activity:v2:lock:" + name, token, ttl);
            return Boolean.TRUE.equals(ok) ? token : null;
        } catch (Exception e) {
            log.debug("[ACTIVITY] lock {} unavailable: {}", name, e.getClass().getSimpleName());
            return null;
        }
    }

    public void unlock(String name, String token) {
        if (token == null) return;
        try {
            String key = "activity:v2:lock:" + name;
            if (token.equals(redis.opsForValue().get(key))) redis.delete(key);
        } catch (Exception ignored) { /* the TTL releases it */ }
    }
}
