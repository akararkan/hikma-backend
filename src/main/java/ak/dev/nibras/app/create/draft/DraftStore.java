package ak.dev.nibras.app.create.draft;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC access to {@code post_drafts}. Drafts are private to their owner: every query is keyed by user as well as id. */
@Repository
public class DraftStore {

    public record Draft(UUID id, UUID userId, String kind, String dataJson, Instant updatedAt) { }

    private final NamedParameterJdbcTemplate jdbc;

    public DraftStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    private static final String COLS = "id, user_id, kind, data::text AS data_json, updated_at";

    private static Draft map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Draft(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("kind"),
                rs.getString("data_json"), rs.getTimestamp("updated_at").toInstant());
    }

    /** Create or replace. A draft id that belongs to someone else is never touched (the conflict update is keyed by user). */
    public boolean upsert(UUID id, UUID userId, String kind, String dataJson) {
        return jdbc.update("""
                INSERT INTO post_drafts (id, user_id, kind, data, updated_at) VALUES (:id, :u, :kind, CAST(:data AS jsonb), now())
                ON CONFLICT (id) DO UPDATE SET kind = EXCLUDED.kind, data = EXCLUDED.data, updated_at = now()
                 WHERE post_drafts.user_id = :u
                """, new MapSqlParameterSource().addValue("id", id).addValue("u", userId).addValue("kind", kind)
                .addValue("data", dataJson)) == 1;
    }

    public Optional<Draft> find(UUID userId, UUID id) {
        return jdbc.query("SELECT " + COLS + " FROM post_drafts WHERE id = :id AND user_id = :u",
                new MapSqlParameterSource("id", id).addValue("u", userId), DraftStore::map).stream().findFirst();
    }

    public List<Draft> list(UUID userId, String kind, Instant before, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM post_drafts WHERE user_id = :u");
        MapSqlParameterSource p = new MapSqlParameterSource("u", userId).addValue("limit", limit);
        if (kind != null) { sql.append(" AND kind = :kind"); p.addValue("kind", kind); }
        if (before != null) { sql.append(" AND updated_at < :before"); p.addValue("before", Timestamp.from(before)); }
        sql.append(" ORDER BY updated_at DESC LIMIT :limit");
        return jdbc.query(sql.toString(), p, DraftStore::map);
    }

    public int count(UUID userId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM post_drafts WHERE user_id = :u", new MapSqlParameterSource("u", userId), Integer.class);
        return n == null ? 0 : n;
    }

    public boolean exists(UUID id) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM post_drafts WHERE id = :id", new MapSqlParameterSource("id", id), Integer.class);
        return n != null && n > 0;
    }

    public int delete(UUID userId, UUID id) {
        return jdbc.update("DELETE FROM post_drafts WHERE id = :id AND user_id = :u", new MapSqlParameterSource("id", id).addValue("u", userId));
    }

    public int deleteAll(UUID userId) {
        return jdbc.update("DELETE FROM post_drafts WHERE user_id = :u", new MapSqlParameterSource("u", userId));
    }

    public int deleteOlderThan(Instant before) {
        return jdbc.update("DELETE FROM post_drafts WHERE updated_at < :before", new MapSqlParameterSource("before", Timestamp.from(before)));
    }
}
