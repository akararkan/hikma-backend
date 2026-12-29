package ak.dev.nibras.app.notify;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Keeps the latest few actors of an inbox row ("up to 3 avatars", brief §3.4) without widening the Cassandra table:
 * a tiny capped Redis list per notification id (90-day TTL, same as the inbox). Losing it only degrades a row to the
 * two actors Cassandra already stores (first and last), never breaks it.
 */
@Component
public class NotificationActorTrail {

    static final int MAX = 3;
    private static final Duration TTL = Duration.ofDays(90);
    private final StringRedisTemplate redis;

    public NotificationActorTrail(StringRedisTemplate redis) { this.redis = redis; }

    private static String key(UUID notificationId) { return "notif:actors:" + notificationId; }

    /** Newest first, de-duplicated, capped at three. Best effort. */
    public void push(UUID notificationId, UUID actorId) {
        if (notificationId == null || actorId == null) return;
        try {
            String k = key(notificationId);
            redis.opsForList().remove(k, 0, actorId.toString());
            redis.opsForList().leftPush(k, actorId.toString());
            redis.opsForList().trim(k, 0, MAX - 1);
            redis.expire(k, TTL);
        } catch (Exception ignored) { /* trail is cosmetic */ }
    }

    public List<UUID> latest(UUID notificationId) {
        List<UUID> out = new ArrayList<>();
        try {
            List<String> raw = redis.opsForList().range(key(notificationId), 0, MAX - 1);
            if (raw != null) for (String s : raw) out.add(UUID.fromString(s));
        } catch (Exception ignored) { /* fall back to the row's own actors */ }
        return out;
    }
}
