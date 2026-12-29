package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.store.StrikeStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public class JdbcStrikeStore implements StrikeStore {

    private final JdbcTemplate jdbc;

    public JdbcStrikeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insertPending(UUID userId, UUID decisionId, Instant now) {
        jdbc.update("INSERT INTO mod_text_strike (user_id, decision_id, state, created_at) VALUES (?, ?, 'pending', ?) ON CONFLICT (decision_id) DO NOTHING",
                userId, decisionId, Sql.ts(now));
    }

    @Override
    public void insertActive(UUID userId, UUID decisionId, Instant now, Instant expiresAt) {
        jdbc.update("INSERT INTO mod_text_strike (user_id, decision_id, state, created_at, active_from, expires_at) VALUES (?, ?, 'active', ?, ?, ?) "
                + "ON CONFLICT (decision_id) DO NOTHING", userId, decisionId, Sql.ts(now), Sql.ts(now), Sql.ts(expiresAt));
    }

    @Override
    public boolean activate(UUID decisionId, Instant now, Instant expiresAt) {
        return jdbc.update("UPDATE mod_text_strike SET state = 'active', active_from = ?, expires_at = ? WHERE decision_id = ? AND state = 'pending'",
                Sql.ts(now), Sql.ts(expiresAt), decisionId) == 1;
    }

    @Override
    public boolean cancel(UUID decisionId) {
        return jdbc.update("UPDATE mod_text_strike SET state = 'cancelled', active_from = NULL, expires_at = NULL WHERE decision_id = ? AND state IN ('pending','active')",
                decisionId) == 1;
    }

    @Override
    public Optional<Row> findByDecision(UUID decisionId) {
        return jdbc.query("SELECT id, user_id, decision_id, state, created_at, active_from, expires_at FROM mod_text_strike WHERE decision_id = ?",
                (rs, n) -> new Row(rs.getLong("id"), Sql.uuid(rs, "user_id"), Sql.uuid(rs, "decision_id"), rs.getString("state"), Sql.instant(rs, "created_at"),
                        Sql.instant(rs, "active_from"), Sql.instant(rs, "expires_at")), decisionId).stream().findFirst();
    }

    @Override
    public Optional<Row> liveForEntity(String entityType, String entityRef) {
        return jdbc.query("SELECT s.id, s.user_id, s.decision_id, s.state, s.created_at, s.active_from, s.expires_at FROM mod_text_strike s "
                + "JOIN mod_text_decision d ON d.id = s.decision_id WHERE d.entity_type = ? AND d.entity_ref = ? AND (s.state = 'pending' OR (s.state = 'active' AND s.expires_at > now())) "
                + "ORDER BY s.id LIMIT 1",
                (rs, n) -> new Row(rs.getLong("id"), Sql.uuid(rs, "user_id"), Sql.uuid(rs, "decision_id"), rs.getString("state"), Sql.instant(rs, "created_at"),
                        Sql.instant(rs, "active_from"), Sql.instant(rs, "expires_at")), entityType, entityRef).stream().findFirst();
    }

    @Override
    public long activeCount(UUID userId, Instant now) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM mod_text_strike WHERE user_id = ? AND state = 'active' AND expires_at > ?", Long.class, userId, Sql.ts(now));
        return n == null ? 0 : n;
    }

    @Override
    public int deleteForUser(UUID userId) {
        return jdbc.update("DELETE FROM mod_text_strike s WHERE s.user_id = ? AND NOT EXISTS "
                + "(SELECT 1 FROM mod_text_review r WHERE r.decision_id = s.decision_id AND r.legal_hold)", userId);
    }
}
