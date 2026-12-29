package ak.dev.nibras.app.chat.extras;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** BF1: JDBC store of {@code chat_group_events} and {@code chat_group_event_rsvps} (migration 020). */
@Component
public class GroupEventStore {

    public record EventRow(UUID id, UUID conversationId, Long messageId, UUID creatorId, String kind, String title,
                           String description, Instant startsAt, Instant endsAt, String placeJson,
                           Integer remindMinutesBefore, Instant reminderDueAt, Instant reminderSentAt,
                           Instant cancelledAt, int version, Instant createdAt, Instant updatedAt) {}

    private static final RowMapper<EventRow> MAP = (rs, i) -> new EventRow(
            rs.getObject("id", UUID.class), rs.getObject("conversation_id", UUID.class), (Long) rs.getObject("message_id"),
            rs.getObject("creator_id", UUID.class), rs.getString("kind"), rs.getString("title"), rs.getString("description"),
            inst(rs, "starts_at"), inst(rs, "ends_at"), rs.getString("place"),
            (Integer) rs.getObject("remind_minutes_before"), inst(rs, "reminder_due_at"), inst(rs, "reminder_sent_at"),
            inst(rs, "cancelled_at"), rs.getInt("version"), inst(rs, "created_at"), inst(rs, "updated_at"));

    private static Instant inst(ResultSet rs, String col) throws SQLException {
        OffsetDateTime t = rs.getObject(col, OffsetDateTime.class);
        return t == null ? null : t.toInstant();
    }

    private static OffsetDateTime odt(Instant i) { return i == null ? null : OffsetDateTime.ofInstant(i, ZoneOffset.UTC); }

    private final NamedParameterJdbcTemplate jdbc;

    public GroupEventStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void insert(EventRow e) {
        jdbc.update("""
                INSERT INTO chat_group_events (id, conversation_id, message_id, creator_id, kind, title, description, starts_at,
                    ends_at, place, remind_minutes_before, reminder_due_at)
                VALUES (:id, :c, :m, :creator, :kind, :title, :descr, :starts, :ends, CAST(:place AS jsonb), :remind, :due)
                """, new MapSqlParameterSource("id", e.id()).addValue("c", e.conversationId()).addValue("m", e.messageId())
                .addValue("creator", e.creatorId()).addValue("kind", e.kind()).addValue("title", e.title())
                .addValue("descr", e.description()).addValue("starts", odt(e.startsAt())).addValue("ends", odt(e.endsAt()))
                .addValue("place", e.placeJson()).addValue("remind", e.remindMinutesBefore()).addValue("due", odt(e.reminderDueAt())));
    }

    public void setMessageId(UUID id, long messageId) {
        jdbc.update("UPDATE chat_group_events SET message_id = :m WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("m", messageId));
    }

    public Optional<EventRow> find(UUID id) {
        List<EventRow> l = jdbc.query("SELECT * FROM chat_group_events WHERE id = :id", new MapSqlParameterSource("id", id), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    /** Upcoming (not ended, not cancelled) first by start, then the most recent past ones; meeting points always. */
    public List<EventRow> list(UUID conversationId, boolean includePast, int limit) {
        return jdbc.query("""
                SELECT * FROM chat_group_events WHERE conversation_id = :c
                  AND (:past OR (cancelled_at IS NULL AND (COALESCE(ends_at, starts_at) IS NULL OR COALESCE(ends_at, starts_at) >= now())))
                ORDER BY (starts_at IS NULL), starts_at ASC, created_at DESC LIMIT :n
                """, new MapSqlParameterSource("c", conversationId).addValue("past", includePast).addValue("n", limit), MAP);
    }

    public int countActive(UUID conversationId) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM chat_group_events WHERE conversation_id = :c AND cancelled_at IS NULL
                  AND (COALESCE(ends_at, starts_at) IS NULL OR COALESCE(ends_at, starts_at) >= now())
                """, new MapSqlParameterSource("c", conversationId), Integer.class);
        return n == null ? 0 : n;
    }

    /** Optimistic update: only when {@code expectedVersion} still matches. Resets the reminder when the time moved. */
    public boolean update(UUID id, int expectedVersion, String title, String description, Instant startsAt, Instant endsAt,
                          String placeJson, Integer remindMinutes, Instant reminderDueAt) {
        return jdbc.update("""
                UPDATE chat_group_events SET title = :title, description = :descr, starts_at = :starts, ends_at = :ends,
                       place = CAST(:place AS jsonb), remind_minutes_before = :remind,
                       reminder_sent_at = CASE WHEN reminder_due_at IS DISTINCT FROM :due THEN NULL ELSE reminder_sent_at END,
                       reminder_due_at = :due, version = version + 1, updated_at = now()
                WHERE id = :id AND version = :v AND cancelled_at IS NULL
                """, new MapSqlParameterSource("id", id).addValue("v", expectedVersion).addValue("title", title)
                .addValue("descr", description).addValue("starts", odt(startsAt)).addValue("ends", odt(endsAt))
                .addValue("place", placeJson).addValue("remind", remindMinutes).addValue("due", odt(reminderDueAt))) > 0;
    }

    public boolean cancel(UUID id) {
        return jdbc.update("UPDATE chat_group_events SET cancelled_at = now(), version = version + 1, updated_at = now() WHERE id = :id AND cancelled_at IS NULL",
                new MapSqlParameterSource("id", id)) > 0;
    }

    /** Upsert one person's answer. */
    public void rsvp(UUID eventId, UUID userId, String response) {
        jdbc.update("""
                INSERT INTO chat_group_event_rsvps (event_id, user_id, response) VALUES (:e, :u, :r)
                ON CONFLICT (event_id, user_id) DO UPDATE SET response = EXCLUDED.response, updated_at = now()
                """, new MapSqlParameterSource("e", eventId).addValue("u", userId).addValue("r", response));
    }

    public void clearRsvp(UUID eventId, UUID userId) {
        jdbc.update("DELETE FROM chat_group_event_rsvps WHERE event_id = :e AND user_id = :u",
                new MapSqlParameterSource("e", eventId).addValue("u", userId));
    }

    /** response → count. */
    public Map<String, Integer> counts(UUID eventId) {
        Map<String, Integer> out = new HashMap<>();
        jdbc.query("SELECT response, count(*) AS n FROM chat_group_event_rsvps WHERE event_id = :e GROUP BY response",
                new MapSqlParameterSource("e", eventId), rs -> { out.put(rs.getString("response"), rs.getInt("n")); });
        return out;
    }

    public Optional<String> responseOf(UUID eventId, UUID userId) {
        List<String> l = jdbc.queryForList("SELECT response FROM chat_group_event_rsvps WHERE event_id = :e AND user_id = :u",
                new MapSqlParameterSource("e", eventId).addValue("u", userId), String.class);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<UUID> responders(UUID eventId, List<String> responses) {
        return jdbc.queryForList("SELECT user_id FROM chat_group_event_rsvps WHERE event_id = :e AND response IN (:r)",
                new MapSqlParameterSource("e", eventId).addValue("r", responses), UUID.class);
    }

    /** user → response, for the attendee list of small groups. */
    public Map<UUID, String> all(UUID eventId) {
        Map<UUID, String> out = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT user_id, response FROM chat_group_event_rsvps WHERE event_id = :e ORDER BY updated_at",
                new MapSqlParameterSource("e", eventId), rs -> { out.put(rs.getObject("user_id", UUID.class), rs.getString("response")); });
        return out;
    }

    /** Events whose reminder is due and not yet sent. */
    public List<EventRow> dueReminders(Instant now, int limit) {
        return jdbc.query("""
                SELECT * FROM chat_group_events WHERE reminder_due_at <= :t AND reminder_sent_at IS NULL AND cancelled_at IS NULL
                ORDER BY reminder_due_at LIMIT :n
                """, new MapSqlParameterSource("t", odt(now)).addValue("n", limit), MAP);
    }

    /** Claims the reminder (exactly once across instances). */
    public boolean claimReminder(UUID id) {
        return jdbc.update("UPDATE chat_group_events SET reminder_sent_at = now() WHERE id = :id AND reminder_sent_at IS NULL",
                new MapSqlParameterSource("id", id)) > 0;
    }

    /** The conversation is gone: its events go with it (coordinates are personal data). */
    public int deleteForConversation(UUID conversationId) {
        jdbc.update("DELETE FROM chat_group_event_rsvps WHERE event_id IN (SELECT id FROM chat_group_events WHERE conversation_id = :c)",
                new MapSqlParameterSource("c", conversationId));
        return jdbc.update("DELETE FROM chat_group_events WHERE conversation_id = :c", new MapSqlParameterSource("c", conversationId));
    }
}
