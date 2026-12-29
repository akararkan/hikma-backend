package ak.dev.nibras.app.appupdate;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** {@link PolicyKv} on the shared Redis. Only keys under {@code app:version-policy:} are ever touched. */
@Component
public class RedisPolicyKv implements PolicyKv {

    private final StringRedisTemplate redis;

    public RedisPolicyKv(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static String checked(String key) {
        if (!key.startsWith(VersionPolicyCache.KEY_PREFIX)) throw new IllegalArgumentException("not an update key");
        return key;
    }

    @Override
    public String get(String key) {
        return redis.opsForValue().get(checked(key));
    }

    @Override
    public void set(String key, String value, Duration ttl) {
        redis.opsForValue().set(checked(key), value, ttl);
    }

    @Override
    public void delete(String key) {
        redis.delete(checked(key));
    }

    @Override
    public long incr(String key, Duration ttlOnCreate) {
        Long n = redis.opsForValue().increment(checked(key));
        if (n == null) throw new IllegalStateException("no counter");
        if (n == 1L) redis.expire(key, ttlOnCreate);
        return n;
    }
}
