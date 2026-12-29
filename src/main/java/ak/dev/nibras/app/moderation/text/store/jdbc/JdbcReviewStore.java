package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class JdbcReviewStore implements ReviewStore {

    private final JdbcTemplate jdbc;

    public JdbcReviewStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SELECT = "SELECT r.id, r.decision_id, r.priority, r.text_snapshot, r.created_at, r.expires_at, r.legal_hold, r.status, "
            + "r.reviewer, r.resolved_at, d.lang, d.surface, d.action, d.score_bucket, d.top_category, d.guard_verdict, d.user_id, d.case_id, d.entity_type, d.strike "
            + "FROM mod_text_review r JOIN mod_text_decision d ON d.id = r.decision_id ";

    /** After its date the copy is scrubbed by the purge (replaced by one dash); until the purge runs it is already not shown. */
    private static boolean textGone(Instant expiresAt, boolean legalHold) {
        return !legalHold && expiresAt != null && expiresAt.isBefore(Instant.now());
    }

    private static RowMapper<Item> mapper(boolean includeText) {
        return (rs, n) -> new Item(rs.getLong("id"), Sql.uuid(rs, "decision_id"), rs.getInt("priority"),
                includeText && !textGone(Sql.instant(rs, "expires_at"), rs.getBoolean("legal_hold")) ? rs.getString("text_snapshot") : null,
                Sql.instant(rs, "created_at"), Sql.instant(rs, "expires_at"), rs.getBoolean("legal_hold"), rs.getString("status"), Sql.uuid(rs, "reviewer"),
                Sql.instant(rs, "resolved_at"), rs.getString("lang"), rs.getString("surface"), rs.getString("action"), Sql.integer(rs, "score_bucket"),
                rs.getString("top_category"), rs.getString("guard_verdict"), Sql.uuid(rs, "user_id"), Sql.uuid(rs, "case_id"), rs.getString("entity_type"),
                rs.getString("strike"));
    }

    @Override
    public long insert(UUID decisionId, int priority, String text, Instant now, Instant expiresAt) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            var ps = con.prepareStatement("INSERT INTO mod_text_review (decision_id, priority, text_snapshot, created_at, expires_at) VALUES (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setObject(1, decisionId);
            ps.setInt(2, priority);
            ps.setString(3, text);
            ps.setObject(4, Sql.ts(now));
            ps.setObject(5, Sql.ts(expiresAt));
            return ps;
        }, kh);
        Number id = kh.getKeys() == null ? null : (Number) kh.getKeys().get("id");
        return id == null ? -1 : id.longValue();
    }

    @Override
    public Optional<Item> find(long id, boolean includeText) {
        return jdbc.query(SELECT + "WHERE r.id = ?", mapper(includeText), id).stream().findFirst();
    }

    @Override
    public Optional<Item> findByDecision(UUID decisionId) {
        return jdbc.query(SELECT + "WHERE r.decision_id = ?", mapper(false), decisionId).stream().findFirst();
    }

    @Override
    public Optional<Item> openForEntity(String entityType, String entityRef) {
        return jdbc.query(SELECT + "WHERE r.status = 'open' AND d.entity_type = ? AND d.entity_ref = ? ORDER BY r.priority, r.id LIMIT 1", mapper(false), entityType, entityRef)
                .stream().findFirst();
    }

    @Override
    public List<Item> openQueue(Set<String> langs, Set<Integer> priorities, Cursor after, int limit) {
        StringBuilder sql = new StringBuilder(SELECT)
                // open items stay while their copy lives; an unanswered hold or child-safety item (priority 1 or 2) stays after its copy is gone;
                // an escalated item stays until a child-safety reviewer answers it
                .append("WHERE ((r.status = 'open' AND (r.expires_at > now() OR r.priority <= 2)) OR r.status = 'escalated') ");
        List<Object> args = new ArrayList<>();
        if (langs != null) {
            if (langs.isEmpty()) return List.of();
            sql.append("AND d.lang IN (").append("?,".repeat(langs.size()), 0, langs.size() * 2 - 1).append(") ");
            args.addAll(langs);
        }
        if (priorities != null) {
            if (priorities.isEmpty()) return List.of();
            sql.append("AND r.priority IN (").append("?,".repeat(priorities.size()), 0, priorities.size() * 2 - 1).append(") ");
            args.addAll(priorities);
        }
        if (after != null) {
            sql.append("AND (r.priority, r.id) > (?, ?) ");
            args.add(after.priority());
            args.add(after.id());
        }
        sql.append("ORDER BY r.priority, r.id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), mapper(true), args.toArray());
    }

    @Override
    public boolean resolve(long id, String status, UUID reviewer, Instant now) {
        // an open item takes any answer; an escalated one only a final answer (and it moves up to priority 1 when it is escalated)
        return jdbc.update("UPDATE mod_text_review SET status = ?, reviewer = ?, resolved_at = ?, priority = CASE WHEN ? = 'escalated' THEN 1 ELSE priority END "
                        + "WHERE id = ? AND (status = 'open' OR (status = 'escalated' AND ? <> 'escalated'))",
                status, reviewer, Sql.ts(now), status, id, status) == 1;
    }

    @Override
    public void setLegalHold(long id, boolean hold) {
        // a hold may lift the 30-day limit: the constraint allows any later date only when legal_hold, so extend the expiry a year when it is set
        if (hold) {
            jdbc.update("UPDATE mod_text_review SET legal_hold = true, expires_at = GREATEST(expires_at, created_at + interval '365 days') WHERE id = ?", id);
        } else {
            jdbc.update("UPDATE mod_text_review SET legal_hold = false, expires_at = LEAST(expires_at, created_at + interval '30 days') WHERE id = ?", id);
        }
    }

    @Override
    public int purgeExpired(Instant now) {
        // answered copies and low-priority open ones are deleted; an unanswered hold, block or child-safety item (priority 1 or 2) and every escalated
        // item keep their ROW (so the queue and the item are never orphaned) but lose the TEXT (a dash is written instead) when the copy expires
        int gone = jdbc.update("DELETE FROM mod_text_review WHERE expires_at < ? AND NOT legal_hold AND (status IN ('upheld','overturned') OR (status = 'open' AND priority = 3))",
                Sql.ts(now));
        int scrubbed = jdbc.update("UPDATE mod_text_review SET text_snapshot = '-' WHERE expires_at < ? AND NOT legal_hold AND text_snapshot <> '-' "
                + "AND ((status = 'open' AND priority <= 2) OR status = 'escalated')", Sql.ts(now));
        return gone + scrubbed;
    }

    @Override
    public int deleteForUser(UUID userId) {
        return jdbc.update("DELETE FROM mod_text_review r USING mod_text_decision d WHERE d.id = r.decision_id AND d.user_id = ? AND NOT r.legal_hold", userId);
    }

    @Override
    public List<QueueAge> queueAges(Instant now) {
        return jdbc.query("SELECT priority, count(*) AS n, floor(extract(epoch FROM (? - min(created_at))) / 60)::bigint AS oldest "
                + "FROM mod_text_review WHERE status IN ('open','escalated') GROUP BY priority ORDER BY priority",
                (rs, i) -> new QueueAge(rs.getInt("priority"), rs.getLong("n"), Sql.longObj(rs, "oldest")), Sql.ts(now));
    }
}
