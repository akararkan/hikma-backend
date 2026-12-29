package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcDecisionStore implements DecisionStore {

    private final JdbcTemplate jdbc;

    public JdbcDecisionStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static final String COLS = "id, created_at, user_id, surface, lang, action, reasons, score_bucket, guard_verdict, lexicon_hits, review, appealable, "
            + "strike, support_card, rescan, model_version, config_version, text_hash, entity_type, entity_ref, revision, case_id, top_category";

    private static final RowMapper<Row> MAP = (rs, n) -> new Row(Sql.uuid(rs, "id"), Sql.instant(rs, "created_at"), Sql.uuid(rs, "user_id"),
            rs.getString("surface"), rs.getString("lang"), rs.getString("action"), Sql.textList(rs, "reasons"), Sql.integer(rs, "score_bucket"),
            rs.getString("guard_verdict"), rs.getInt("lexicon_hits"), rs.getBoolean("review"), rs.getBoolean("appealable"), rs.getString("strike"),
            rs.getBoolean("support_card"), rs.getBoolean("rescan"), rs.getString("model_version"), rs.getString("config_version"),
            rs.getBytes("text_hash"), rs.getString("entity_type"), rs.getString("entity_ref"), Sql.integer(rs, "revision"), Sql.uuid(rs, "case_id"),
            rs.getString("top_category"));

    @Override
    public void insert(Row r) {
        jdbc.update("INSERT INTO mod_text_decision (" + COLS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", ps -> {
            int i = 1;
            ps.setObject(i++, r.id());
            ps.setObject(i++, Sql.ts(r.createdAt()));
            ps.setObject(i++, r.userId());
            ps.setString(i++, r.surface());
            ps.setString(i++, r.lang());
            ps.setString(i++, r.action());
            ps.setArray(i++, Sql.textArray(ps.getConnection(), r.reasons()));
            ps.setObject(i++, r.scoreBucket());
            ps.setString(i++, r.guardVerdict());
            ps.setInt(i++, Math.min(50, r.lexiconHits()));
            ps.setBoolean(i++, r.review());
            ps.setBoolean(i++, r.appealable());
            ps.setString(i++, r.strike());
            ps.setBoolean(i++, r.supportCard());
            ps.setBoolean(i++, r.rescan());
            ps.setString(i++, r.modelVersion());
            ps.setString(i++, r.configVersion());
            ps.setBytes(i++, r.textHash());
            ps.setString(i++, r.entityType());
            ps.setString(i++, r.entityRef());
            ps.setObject(i++, r.revision());
            ps.setObject(i++, r.caseId());
            ps.setString(i, r.topCategory());
        });
    }

    @Override
    public void markRaised(UUID decisionId) {
        jdbc.update("UPDATE mod_text_decision SET raised = true WHERE id = ?", decisionId);
    }

    @Override
    public boolean raised(UUID decisionId) {
        Boolean b = jdbc.query("SELECT raised FROM mod_text_decision WHERE id = ?", (rs, n) -> rs.getBoolean(1), decisionId).stream().findFirst().orElse(false);
        return Boolean.TRUE.equals(b);
    }

    @Override
    public Optional<Row> find(UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_decision WHERE id = ?", MAP, id).stream().findFirst();
    }

    @Override
    public List<Row> listForUser(UUID userId, Instant since, Instant before, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_decision WHERE user_id = ? AND created_at >= ? AND created_at < ? "
                + "AND entity_type IS NOT NULL AND action IN ('limit','hold','block','escalate') ORDER BY created_at DESC, id DESC LIMIT ?",
                MAP, userId, Sql.ts(since), Sql.ts(before), limit);
    }

    @Override
    public Optional<Row> latestForEntity(String entityType, String entityRef) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_decision WHERE entity_type = ? AND entity_ref = ? ORDER BY created_at DESC, id DESC LIMIT 1",
                MAP, entityType, entityRef).stream().findFirst();
    }

    @Override
    public void attachCase(UUID decisionId, UUID caseId) {
        jdbc.update("UPDATE mod_text_decision SET case_id = ? WHERE id = ?", caseId, decisionId);
    }

    @Override
    public List<Row> rescanCandidates(Instant since, Instant before, int limit) {
        return jdbc.query("SELECT " + COLS + " FROM mod_text_decision WHERE rescan AND entity_type IS NOT NULL AND created_at >= ? AND created_at < ? "
                + "ORDER BY created_at, id LIMIT ?", MAP, Sql.ts(since), Sql.ts(before), limit);
    }

    @Override
    public void clearRescan(UUID decisionId) {
        jdbc.update("UPDATE mod_text_decision SET rescan = false WHERE id = ?", decisionId);
    }

    @Override
    public int deleteForUser(UUID userId) {
        return jdbc.update("DELETE FROM mod_text_decision d WHERE d.user_id = ? AND NOT EXISTS "
                + "(SELECT 1 FROM mod_text_review r WHERE r.decision_id = d.id AND r.legal_hold)", userId);
    }

    @Override
    public int deleteOlderThan(Instant before) {
        return jdbc.update("DELETE FROM mod_text_decision d WHERE d.created_at < ? AND NOT EXISTS "
                + "(SELECT 1 FROM mod_text_review r WHERE r.decision_id = d.id AND r.legal_hold)", Sql.ts(before));
    }

    @Override
    public List<StatRow> stats(int weeks) {
        return jdbc.query("SELECT to_char(date_trunc('week', created_at AT TIME ZONE 'UTC'), 'IYYY-\"W\"IW') AS week, lang, action, surface, count(*) AS n "
                + "FROM mod_text_decision WHERE created_at >= now() - (? * interval '1 week') GROUP BY 1, 2, 3, 4 ORDER BY 1 DESC, 2, 3, 4",
                (rs, n) -> new StatRow(rs.getString("week"), rs.getString("lang"), rs.getString("action"), rs.getString("surface"), rs.getLong("n")),
                Math.max(1, Math.min(52, weeks)));
    }
}
