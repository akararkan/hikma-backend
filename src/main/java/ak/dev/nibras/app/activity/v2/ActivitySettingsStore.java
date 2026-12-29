package ak.dev.nibras.app.activity.v2;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC access to {@code activity_settings} (Liquibase 033). No row = history on, no auto-delete. */
@Repository
public class ActivitySettingsStore {

    /** A user with an auto-delete choice, for the retention job. */
    public record AutoDelete(UUID userId, int days) {}

    private final NamedParameterJdbcTemplate jdbc;

    public ActivitySettingsStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<ActivityDtos.Settings> find(UUID userId) {
        List<ActivityDtos.Settings> rows = jdbc.query("""
                SELECT history_paused, auto_delete_days FROM activity_settings WHERE user_id = :u
                """, new MapSqlParameterSource("u", userId), (rs, i) -> settingsRow(rs));
        return rows.stream().findFirst();
    }

    /** {@code auto_delete_days} is nullable: read it as an object (a primitive read turns NULL into 0). */
    static ActivityDtos.Settings settingsRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ActivityDtos.Settings(rs.getBoolean(1), rs.getObject(2, Integer.class));
    }

    public void upsert(UUID userId, boolean historyPaused, Integer autoDeleteDays) {
        jdbc.update("""
                INSERT INTO activity_settings (user_id, history_paused, auto_delete_days, updated_at)
                VALUES (:u, :p, :d, now())
                ON CONFLICT (user_id) DO UPDATE SET history_paused = EXCLUDED.history_paused,
                       auto_delete_days = EXCLUDED.auto_delete_days, updated_at = now()
                """, new MapSqlParameterSource("u", userId).addValue("p", historyPaused)
                        .addValue("d", autoDeleteDays, java.sql.Types.INTEGER));
    }

    /** Keyset page of users who chose an auto-delete period, ordered by user id. */
    public List<AutoDelete> autoDeletePage(UUID afterUserId, int limit) {
        MapSqlParameterSource p = new MapSqlParameterSource("n", limit);
        String sql;
        if (afterUserId == null) {
            sql = """
                SELECT user_id, auto_delete_days FROM activity_settings
                WHERE auto_delete_days IS NOT NULL ORDER BY user_id LIMIT :n
                """;
        } else {
            sql = """
                SELECT user_id, auto_delete_days FROM activity_settings
                WHERE auto_delete_days IS NOT NULL AND user_id > :after ORDER BY user_id LIMIT :n
                """;
            p.addValue("after", afterUserId);
        }
        return jdbc.query(sql, p, (rs, i) -> new AutoDelete(rs.getObject(1, UUID.class), rs.getInt(2)));
    }

    /** Account deletion. */
    public void delete(UUID userId) {
        jdbc.update("DELETE FROM activity_settings WHERE user_id = :u", new MapSqlParameterSource("u", userId));
    }
}
