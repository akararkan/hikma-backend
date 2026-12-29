package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.store.AppealStore;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcAppealStore implements AppealStore {

    private final JdbcTemplate jdbc;

    public JdbcAppealStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLS = "a.id, a.decision_id, a.user_id, a.note, a.created_at, a.status, a.reviewer, a.resolved_at";

    private static final RowMapper<Row> MAP = (rs, n) -> new Row(rs.getLong("id"), Sql.uuid(rs, "decision_id"), Sql.uuid(rs, "user_id"), rs.getString("note"),
            Sql.instant(rs, "created_at"), rs.getString("status"), Sql.uuid(rs, "reviewer"), Sql.instant(rs, "resolved_at"));

    @Override
    public Optional<Long> insert(UUID decisionId, UUID userId, String note, Instant now) {
        KeyHolder kh = new GeneratedKeyHolder();
        try {
            jdbc.update(con -> {
                var ps = con.prepareStatement("INSERT INTO mod_text_appeal (decision_id, user_id, note, created_at) VALUES (?,?,?,?)",
                        Statement.RETURN_GENERATED_KEYS);
                ps.setObject(1, decisionId);
                ps.setObject(2, userId);
                ps.setString(3, note);
                ps.setObject(4, Sql.ts(now));
                return ps;
            }, kh);
        } catch (DuplicateKeyException e) {
            return Optional.empty();
        }
        Number id = kh.getKeys() == null ? null : (Number) kh.getKeys().get("id");
        return id == null ? Optional.empty() : Optional.of(id.longValue());
    }

    @Override
    public Optional<Row> find(long id) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_appeal a WHERE a.id = ?", MAP, id).stream().findFirst();
    }

    @Override
    public Optional<Row> findByDecision(UUID decisionId) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_appeal a WHERE a.decision_id = ?", MAP, decisionId).stream().findFirst();
    }

    @Override
    public List<Item> listOpen(long afterId, int limit) {
        return jdbc.query("SELECT " + COLS + ", d.surface, d.lang, d.action, d.case_id, d.entity_type, r.reviewer AS first_reviewer "
                + "FROM mod_text_appeal a JOIN mod_text_decision d ON d.id = a.decision_id LEFT JOIN mod_text_review r ON r.decision_id = d.id "
                + "WHERE a.status = 'open' AND a.id > ? ORDER BY a.id LIMIT ?",
                (rs, n) -> new Item(MAP.mapRow(rs, n), rs.getString("surface"), rs.getString("lang"), rs.getString("action"), Sql.uuid(rs, "first_reviewer"),
                        Sql.uuid(rs, "case_id"), rs.getString("entity_type")), afterId, limit);
    }

    @Override
    public boolean resolve(long id, String status, UUID reviewer, Instant now) {
        return jdbc.update("UPDATE mod_text_appeal SET status = ?, reviewer = ?, resolved_at = ? WHERE id = ? AND status = 'open'",
                status, reviewer, Sql.ts(now), id) == 1;
    }

    @Override
    public int deleteForUser(UUID userId) {
        return jdbc.update("DELETE FROM mod_text_appeal a WHERE a.user_id = ? AND NOT EXISTS "
                + "(SELECT 1 FROM mod_text_review r WHERE r.decision_id = a.decision_id AND r.legal_hold)", userId);
    }

    @Override
    public List<LangStat> overturnByLang(Instant since) {
        return jdbc.query("SELECT d.lang, count(*) AS n, count(*) FILTER (WHERE a.status = 'overturned') AS o FROM mod_text_appeal a "
                + "JOIN mod_text_decision d ON d.id = a.decision_id WHERE a.status <> 'open' AND a.resolved_at >= ? GROUP BY d.lang ORDER BY d.lang",
                (rs, n) -> new LangStat(rs.getString("lang"), rs.getLong("n"), rs.getLong("o")), Sql.ts(since));
    }

    @Override
    public long[] openCountAndOldestMinutes(Instant now) {
        return jdbc.query("SELECT count(*) AS n, COALESCE(floor(extract(epoch FROM (? - min(created_at))) / 60), 0)::bigint AS oldest "
                + "FROM mod_text_appeal WHERE status = 'open'", (rs, i) -> new long[]{rs.getLong("n"), rs.getLong("oldest")}, Sql.ts(now)).get(0);
    }
}
