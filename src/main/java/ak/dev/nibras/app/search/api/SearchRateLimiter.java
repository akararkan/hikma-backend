package ak.dev.nibras.app.search.api;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/** Fixed-window per-user (or per-IP) limiter on Redis. Fails OPEN when Redis is down: rate limits are abuse control, not a gate. */
// Explicit bean name: the default ("rateLimiter") collides with common.cache.SearchRateLimiter and stopped the whole context starting.
@Component("searchRateLimiter")
public class SearchRateLimiter {

    private final StringRedisTemplate redis;

    public SearchRateLimiter(StringRedisTemplate redis) { this.redis = redis; }

    public boolean allow(String bucket, String who, int perMinute) {
        try {
            String key = "search:rl:" + bucket + ":" + who + ":" + (System.currentTimeMillis() / 60_000);
            Long n = redis.opsForValue().increment(key);
            if (n != null && n == 1) redis.expire(key, Duration.ofSeconds(70));
            return n == null || n <= perMinute;
        } catch (Exception e) {
            return true;
        }
    }

    public static String who(UUID user, String ip) { return user != null ? user.toString() : "ip:" + ip; }
}
