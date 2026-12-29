package ak.dev.nibras.app.chat.location;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** PostgreSQL access for {@code chat_live_location_sessions}. There is no coordinate column — by design. */
@Component
public class LiveLocationStore {

    private final NamedParameterJdbcTemplate jdbc;

    public LiveLocationStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Session(UUID id, long messageId, UUID userId, UUID conversationId, boolean approximate,
                          Instant startedAt, Instant endsAt, int extendedCount, Instant endedAt, String endReason) {
        public boolean active() { return endedAt == null; }
    }

    private static final RowMapper<Session> MAP = (rs, i) -> new Session(
            rs.getObject("id", UUID.class), rs.getLong("message_id"), rs.getObject("user_id", UUID.class),
            rs.getObject("conversation_id", UUID.class), rs.getBoolean("approximate"),
            rs.getObject("started_at", OffsetDateTime.class).toInstant(), rs.getObject("ends_at", OffsetDateTime.class).toInstant(),
            rs.getInt("extended_count"),
            rs.getObject("ended_at", OffsetDateTime.class) == null ? null : rs.getObject("ended_at", OffsetDateTime.class).toInstant(),
            rs.getString("end_reason"));

    private static OffsetDateTime at(Instant i) { return OffsetDateTime.ofInstant(i, ZoneOffset.UTC); }

    public void insert(UUID id, long messageId, UUID userId, UUID conversationId, boolean approximate, Instant endsAt) {
        jdbc.update("""
                INSERT INTO chat_live_location_sessions (id, message_id, user_id, conversation_id, approximate, ends_at)
                VALUES (:id, :m, :u, :c, :a, :e)
                """, new MapSqlParameterSource("id", id).addValue("m", messageId).addValue("u", userId)
                .addValue("c", conversationId).addValue("a", approximate).addValue("e", at(endsAt)));
    }

    public Optional<Session> find(UUID id) {
        List<Session> l = jdbc.query("SELECT * FROM chat_live_location_sessions WHERE id = :id", new MapSqlParameterSource("id", id), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public Optional<Session> findByMessage(long messageId) {
        List<Session> l = jdbc.query("SELECT * FROM chat_live_location_sessions WHERE message_id = :m", new MapSqlParameterSource("m", messageId), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<Session> activeByUser(UUID userId) {
        return jdbc.query("SELECT * FROM chat_live_location_sessions WHERE user_id = :u AND ended_at IS NULL ORDER BY started_at DESC",
                new MapSqlParameterSource("u", userId), MAP);
    }

    public Optional<Session> activeInConversation(UUID userId, UUID conversationId) {
        List<Session> l = jdbc.query("SELECT * FROM chat_live_location_sessions WHERE user_id = :u AND conversation_id = :c AND ended_at IS NULL",
                new MapSqlParameterSource("u", userId).addValue("c", conversationId), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<Session> activeInConversation(UUID conversationId) {
        return jdbc.query("SELECT * FROM chat_live_location_sessions WHERE conversation_id = :c AND ended_at IS NULL",
                new MapSqlParameterSource("c", conversationId), MAP);
    }

    public List<Session> expired(Instant now, int limit) {
        return jdbc.query("SELECT * FROM chat_live_location_sessions WHERE ended_at IS NULL AND ends_at <= :t ORDER BY ends_at LIMIT :n",
                new MapSqlParameterSource("t", at(now)).addValue("n", limit), MAP);
    }

    public List<Session> activeBatch(int limit) {
        return jdbc.query("SELECT * FROM chat_live_location_sessions WHERE ended_at IS NULL ORDER BY started_at LIMIT :n",
                new MapSqlParameterSource("n", limit), MAP);
    }

    /** CAS: ends the session once. @return false when it had already ended (so exactly one caller emits the event). */
    public boolean end(UUID id, String reason) {
        return jdbc.update("UPDATE chat_live_location_sessions SET ended_at = now(), end_reason = :r WHERE id = :id AND ended_at IS NULL",
                new MapSqlParameterSource("id", id).addValue("r", reason)) > 0;
    }

    public boolean extend(UUID id, Instant newEndsAt) {
        return jdbc.update("""
                UPDATE chat_live_location_sessions SET ends_at = :e, extended_count = extended_count + 1
                WHERE id = :id AND ended_at IS NULL
                """, new MapSqlParameterSource("id", id).addValue("e", at(newEndsAt))) > 0;
    }
}
