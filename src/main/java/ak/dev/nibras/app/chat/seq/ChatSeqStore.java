package ak.dev.nibras.app.chat.seq;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Per-conversation message numbers and durable send idempotency (change set 034; nibras-mobile docs/chat/BRIEF.md §15).
 *
 * <ul>
 *   <li>{@link #assign} gives a VISIBLE message the next number of its conversation. It runs in the caller's
 *       transaction: the counter bump and the seq row commit or roll back together, so numbers have no holes.
 *       Assigning twice returns the first number.</li>
 *   <li>{@link #after} is the catch-up read: every numbered message after {@code afterSeq}, oldest first, plus
 *       whether more remain.</li>
 *   <li>{@link #claimClientId} records (conversation, sender, client id) before the message is written. A second
 *       send with the same key gets the first message id back. While the first send is still in flight, Postgres
 *       makes the second wait on the row, then answers.</li>
 * </ul>
 * Nothing here logs message content; this class never sees any.
 */
@Component
public class ChatSeqStore {

    /** One page of catch-up: (seq, message id) pairs oldest first, and whether more numbers follow. */
    public record Entry(long seq, long messageId) {}
    public record Page(List<Entry> entries, boolean hasMore, long lastSeq) {}

    /** Client ids the store keeps durably. Anything else (legacy formats) falls back to the Redis claim only. */
    private static final java.util.regex.Pattern CLIENT_ID = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private final NamedParameterJdbcTemplate jdbc;

    public ChatSeqStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public static boolean storableClientId(String clientId) {
        return clientId != null && CLIENT_ID.matcher(clientId).matches();
    }

    /** The number of a visible message: the existing one, or the conversation's next. */
    public long assign(UUID conversationId, long messageId) {
        var p = new MapSqlParameterSource().addValue("cid", conversationId).addValue("mid", messageId);
        List<Long> existing = jdbc.queryForList(
                "SELECT seq FROM chat_message_seq WHERE message_id = :mid", p, Long.class);
        if (!existing.isEmpty()) return existing.get(0);
        // The UPDATE takes the conversation row lock, so two sends in one conversation are numbered one after the
        // other; the lock is held to commit, which is the cost of a gap-free count.
        Long seq = jdbc.queryForObject(
                "UPDATE conversations SET last_seq = last_seq + 1 WHERE id = :cid RETURNING last_seq", p, Long.class);
        if (seq == null) throw new IllegalStateException("conversation missing while numbering a message");
        jdbc.update("INSERT INTO chat_message_seq (conversation_id, seq, message_id) VALUES (:cid, :seq, :mid)",
                p.addValue("seq", seq));
        return seq;
    }

    /** Numbers of the given messages (those without one are absent). */
    public Map<Long, Long> seqsOf(Collection<Long> messageIds) {
        Map<Long, Long> out = new HashMap<>();
        if (messageIds == null || messageIds.isEmpty()) return out;
        jdbc.query("SELECT message_id, seq FROM chat_message_seq WHERE message_id IN (:ids)",
                new MapSqlParameterSource("ids", messageIds),
                rs -> { out.put(rs.getLong("message_id"), rs.getLong("seq")); });
        return out;
    }

    /** Catch-up: numbered messages after {@code afterSeq}, oldest first, at most {@code limit}. */
    public Page after(UUID conversationId, long afterSeq, int limit) {
        int n = Math.max(1, Math.min(limit, 200));
        var p = new MapSqlParameterSource().addValue("cid", conversationId)
                .addValue("after", Math.max(0L, afterSeq)).addValue("n", n + 1);
        List<Entry> rows = jdbc.query("""
                SELECT seq, message_id FROM chat_message_seq
                 WHERE conversation_id = :cid AND seq > :after
                 ORDER BY seq LIMIT :n
                """, p, (rs, i) -> new Entry(rs.getLong("seq"), rs.getLong("message_id")));
        boolean more = rows.size() > n;
        List<Entry> page = more ? rows.subList(0, n) : rows;
        Long last = jdbc.queryForObject("SELECT last_seq FROM conversations WHERE id = :cid", p, Long.class);
        return new Page(List.copyOf(page), more, last == null ? 0L : last);
    }

    /**
     * Claims (conversation, sender, client id) for {@code messageId}. Returns {@code null} when this send owns the
     * key, or the message id of the earlier send with the same key. Unstorable keys are never claimed here.
     */
    public Long claimClientId(UUID conversationId, UUID senderId, String clientId, long messageId) {
        if (!storableClientId(clientId)) return null;
        var p = new MapSqlParameterSource().addValue("cid", conversationId).addValue("sid", senderId)
                .addValue("client", clientId).addValue("mid", messageId);
        List<Long> mine = jdbc.queryForList("""
                INSERT INTO chat_message_client_ids (conversation_id, sender_id, client_id, message_id)
                VALUES (:cid, :sid, :client, :mid)
                ON CONFLICT (conversation_id, sender_id, client_id) DO NOTHING
                RETURNING message_id
                """, p, Long.class);
        if (!mine.isEmpty()) return null;
        List<Long> earlier = jdbc.queryForList("""
                SELECT message_id FROM chat_message_client_ids
                 WHERE conversation_id = :cid AND sender_id = :sid AND client_id = :client
                """, p, Long.class);
        return earlier.isEmpty() ? null : earlier.get(0);
    }
}
