package ak.dev.nibras.app.feed.store;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * Profile visits ({@code profile_visits}): how often a viewer opened a person's profile in the last days. A PRIVATE
 * ranking input only — never exposed to the profile owner, never part of any social headline (feed spec §3.3 rule 3).
 *
 * <p>The per-day counter is capped (50, the table's check) so a refresh loop cannot manufacture closeness, and
 * {@link ak.dev.nibras.app.feed.FeedMaintenanceJob} purges rows after 30 days.</p>
 */
@Component
public class ProfileVisitStore {

    public static final int RETENTION_DAYS = 30;
    private static final int DAILY_CAP = 50;

    private final NamedParameterJdbcTemplate jdbc;

    public ProfileVisitStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** Count one visit today. No-op for anonymous / self visits. @return whether a row was written. */
    public boolean record(UUID viewer, UUID target) {
        if (viewer == null || target == null || viewer.equals(target)) return false;
        return jdbc.update("""
                INSERT INTO profile_visits (viewer_id, target_id, day, visits) VALUES (:v, :t, CURRENT_DATE, 1)
                ON CONFLICT (viewer_id, target_id, day) DO UPDATE SET visits = LEAST(profile_visits.visits + 1, :cap)
                """, new MapSqlParameterSource("v", viewer).addValue("t", target).addValue("cap", DAILY_CAP)) > 0;
    }

    /** Visits in the last {@code days} days (today included) per target, for the actors that have any. */
    public Map<UUID, Double> recent(UUID viewer, Collection<UUID> targets, int days) {
        Map<UUID, Double> out = new HashMap<>();
        if (viewer == null || targets == null || targets.isEmpty()) return out;
        jdbc.query("""
                SELECT target_id, SUM(visits) AS n FROM profile_visits
                 WHERE viewer_id = :v AND target_id = ANY(:t) AND day > CURRENT_DATE - :d
                 GROUP BY target_id
                """, new MapSqlParameterSource("v", viewer).addValue("t", uuids(targets)).addValue("d", Math.max(1, days)),
                rs -> { out.put(UUID.fromString(rs.getString("target_id")), rs.getDouble("n")); });
        return out;
    }

    /** Retention: rows older than {@link #RETENTION_DAYS}. */
    public int purge() {
        return jdbc.update("DELETE FROM profile_visits WHERE day < CURRENT_DATE - :d", new MapSqlParameterSource("d", RETENTION_DAYS));
    }
}
