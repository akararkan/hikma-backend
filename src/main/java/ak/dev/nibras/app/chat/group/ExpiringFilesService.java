package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.media.service.MediaIngestService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Disappearing messages must take their FILES with them (spec §7.3, §8). Cassandra expires the message rows by TTL,
 * but a stored object has no TTL, so each file of a disappearing message is recorded here with its expiry and a
 * sweeper deletes it at the same moment. Forwarded messages never register (their files belong to the original).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ExpiringFilesService {

    private final NamedParameterJdbcTemplate jdbc;
    private final MediaIngestService mediaIngest;

    public void register(UUID cid, long messageId, Collection<String> storageKeys, LocalDateTime expiresAt) {
        for (String key : storageKeys) {
            if (key == null || key.isBlank()) continue;
            jdbc.update("INSERT INTO chat_expiring_files (conversation_id, message_id, storage_key, expires_at) VALUES (:c,:m,:k,:e)",
                    new MapSqlParameterSource("c", cid).addValue("m", messageId).addValue("k", key).addValue("e", Timestamp.valueOf(expiresAt)));
        }
    }

    /** Deletes due files in small batches. @return how many objects were removed. */
    public int sweep(int limit) {
        List<Object[]> due = jdbc.query("SELECT id, storage_key FROM chat_expiring_files WHERE expires_at <= now() ORDER BY expires_at LIMIT :l",
                new MapSqlParameterSource("l", limit), (rs, i) -> new Object[]{rs.getLong(1), rs.getString(2)});
        int removed = 0;
        for (Object[] row : due) {
            try {
                mediaIngest.deleteByStorageKey((String) row[1]);
                removed++;
            } catch (Exception e) {
                // Best effort and never a retry loop: the object may already be gone (a thumbnail key shares its asset
                // with the file, a moderation delete may have run first). The media pipeline's own sweepers catch strays.
                log.warn("[GROUP] expired-file delete failed for row {}: {}", row[0], e.getMessage());
            }
            jdbc.update("DELETE FROM chat_expiring_files WHERE id=:i", new MapSqlParameterSource("i", row[0]));
        }
        return removed;
    }

    /** A message deleted early takes its registrations with it (the normal delete path already removed the objects). */
    public void forget(long messageId) {
        jdbc.update("DELETE FROM chat_expiring_files WHERE message_id=:m", new MapSqlParameterSource("m", messageId));
    }
}
