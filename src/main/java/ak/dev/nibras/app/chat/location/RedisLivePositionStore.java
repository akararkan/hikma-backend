package ak.dev.nibras.app.chat.location;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Redis implementation: {@code chat:live:pos:{id}} = "lat|lng|accuracy|epochMs" with a TTL; no history is kept. */
@Component
@RequiredArgsConstructor
public class RedisLivePositionStore implements LivePositionStore {

    private final StringRedisTemplate redis;

    private static String posKey(UUID id)   { return "chat:live:pos:" + id; }
    private static String watchKey(UUID id) { return "chat:live:watch:" + id; }

    @Override
    public void put(UUID sessionId, Stored p, Duration ttl) {
        String v = String.format(Locale.ROOT, "%.7f|%.7f|%s|%d", p.lat(), p.lng(), p.accuracyM() == null ? "" : String.valueOf(p.accuracyM()), p.epochMs());
        redis.opsForValue().set(posKey(sessionId), v, ttl);
    }

    @Override
    public Optional<Stored> get(UUID sessionId) {
        String v = redis.opsForValue().get(posKey(sessionId));
        if (v == null) return Optional.empty();
        try {
            String[] p = v.split("\\|", -1);
            return Optional.of(new Stored(Double.parseDouble(p[0]), Double.parseDouble(p[1]),
                    p[2].isEmpty() ? null : Double.valueOf(p[2]), Long.parseLong(p[3])));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    @Override
    public void delete(UUID sessionId) {
        redis.delete(posKey(sessionId));
        redis.delete(watchKey(sessionId));
    }

    @Override
    public void watch(UUID sessionId, UUID viewer, Duration ttl) {
        redis.opsForSet().add(watchKey(sessionId), viewer.toString());
        redis.expire(watchKey(sessionId), ttl);
    }

    @Override
    public Set<UUID> watchers(UUID sessionId) {
        Set<String> raw = redis.opsForSet().members(watchKey(sessionId));
        Set<UUID> out = new HashSet<>();
        if (raw != null) for (String s : raw) { try { out.add(UUID.fromString(s)); } catch (IllegalArgumentException ignored) { /* skip */ } }
        return out;
    }
}
