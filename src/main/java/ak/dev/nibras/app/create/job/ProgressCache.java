package ak.dev.nibras.app.create.job;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * {@code job:{id}:progress} in Redis (spec section 5.8): fast, short-lived progress writes. PostgreSQL only gets the value on a
 * state change. Redis being down is never an error: the database value is just a little behind.
 */
@Slf4j
@Component
public class ProgressCache {

    private static final Duration TTL = Duration.ofMinutes(10);

    private final StringRedisTemplate redis;

    public ProgressCache(StringRedisTemplate redis) { this.redis = redis; }

    public void put(UUID jobId, int pct) {
        try { redis.opsForValue().set(key(jobId), Integer.toString(pct), TTL); }
        catch (RuntimeException e) { log.debug("[CREATE] progress cache write skipped: {}", e.getMessage()); }
    }

    /** @return the cached percent, or -1 when there is none */
    public int get(UUID jobId) {
        try {
            String v = redis.opsForValue().get(key(jobId));
            return v == null ? -1 : Integer.parseInt(v);
        } catch (RuntimeException e) { return -1; }
    }

    public void evict(UUID jobId) {
        try { redis.delete(key(jobId)); } catch (RuntimeException ignored) { /* best effort */ }
    }

    static String key(UUID jobId) { return "job:" + jobId + ":progress"; }
}
