package ak.dev.nibras.app.notify;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The per-row "seen" state (brief §6.5). Rows live in Cassandra, where adding a column to a table clustered by time
 * would be a schema migration; "seen" is a small side set in PostgreSQL instead. "Read" implies "seen".
 * A row that receives a new actor is {@link #clear cleared} so it counts as unseen again.
 */
@Component
@RequiredArgsConstructor
public class NotificationSeenStore {

    private final NamedParameterJdbcTemplate jdbc;

    /** Mark seen (idempotent). Returns how many rows were newly marked. */
    public int markSeen(UUID userId, Collection<UUID> ids) {
        int n = 0;
        for (UUID id : ids) {
            n += jdbc.update("INSERT INTO notification_seen (user_id, notification_id) VALUES (:u, :n) ON CONFLICT DO NOTHING",
                    Map.of("u", userId, "n", id));
        }
        return n;
    }

    public Set<UUID> seenAmong(UUID userId, Collection<UUID> ids) {
        if (ids.isEmpty()) return Set.of();
        Set<UUID> out = new HashSet<>();
        jdbc.query("SELECT notification_id FROM notification_seen WHERE user_id = :u AND notification_id IN (:ids)",
                new MapSqlParameterSource("u", userId).addValue("ids", ids),
                rs -> { out.add(rs.getObject(1, UUID.class)); });
        return out;
    }

    public void clear(UUID userId, UUID notificationId) {
        jdbc.update("DELETE FROM notification_seen WHERE user_id = :u AND notification_id = :n", Map.of("u", userId, "n", notificationId));
    }

    public void clearAllFor(UUID userId) {
        jdbc.update("DELETE FROM notification_seen WHERE user_id = :u", Map.of("u", userId));
    }
}
