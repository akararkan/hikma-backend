package ak.dev.nibras.app.moderation.text.store.jdbc;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Repository
public class JdbcConfigStore implements ConfigStore {

    private final JdbcTemplate jdbc;

    public JdbcConfigStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Snapshot load() {
        Snapshot[] holder = new Snapshot[1];
        Map<String, Surface> surfaces = new LinkedHashMap<>();
        for (String s : TextMod.SURFACES) surfaces.put(s, new Surface("off", 0));
        jdbc.query("SELECT scope, mode, rollout_percent, thresholds::text AS thresholds, guard_enabled, guard_all_uncovered, guard_from, strike_days, "
                + "config_version, updated_by, updated_at FROM mod_text_config", rs -> {
            String scope = rs.getString("scope");
            if (scope.equals("*")) {
                holder[0] = new Snapshot(rs.getLong("config_version"), rs.getString("thresholds"), rs.getBoolean("guard_enabled"),
                        rs.getBoolean("guard_all_uncovered"), rs.getDouble("guard_from"), rs.getInt("strike_days"), surfaces, Sql.instant(rs, "updated_at"),
                        Sql.uuid(rs, "updated_by"));
            } else {
                surfaces.put(scope, new Surface(rs.getString("mode"), rs.getInt("rollout_percent")));
            }
        });
        if (holder[0] == null) throw new IllegalStateException("mod_text_config has no global row");
        return holder[0];
    }

    @Override
    @Transactional
    public long save(long expectedVersion, Snapshot next, UUID by, String beforeJson, String afterJson, Instant now) {
        long newVersion = expectedVersion + 1;
        int n = jdbc.update("UPDATE mod_text_config SET thresholds = CAST(? AS jsonb), guard_enabled = ?, guard_all_uncovered = ?, guard_from = ?, strike_days = ?, "
                + "config_version = ?, updated_by = ?, updated_at = ? WHERE scope = '*' AND config_version = ?",
                next.thresholdsJson(), next.guardEnabled(), next.guardAllUncovered(), next.guardFrom(), next.strikeDays(), newVersion, by, Sql.ts(now),
                expectedVersion);
        if (n != 1) return -1;
        for (Map.Entry<String, Surface> e : next.surfaces().entrySet()) {
            jdbc.update("UPDATE mod_text_config SET mode = ?, rollout_percent = ?, config_version = ?, updated_by = ?, updated_at = ? WHERE scope = ?",
                    e.getValue().mode(), e.getValue().rolloutPercent(), newVersion, by, Sql.ts(now), e.getKey());
        }
        jdbc.update("INSERT INTO mod_text_config_audit (scope, changed_at, changed_by, before, after) VALUES ('*', ?, ?, CAST(? AS jsonb), CAST(? AS jsonb))",
                Sql.ts(now), by, beforeJson, afterJson);
        return newVersion;
    }

    @Override
    public List<AuditRow> history(int limit) {
        return jdbc.query("SELECT changed_at, changed_by, after::text AS after FROM mod_text_config_audit WHERE scope = '*' ORDER BY id DESC LIMIT ?",
                (rs, n) -> new AuditRow(Sql.instant(rs, "changed_at"), Sql.uuid(rs, "changed_by"), rs.getString("after")), limit);
    }
}
