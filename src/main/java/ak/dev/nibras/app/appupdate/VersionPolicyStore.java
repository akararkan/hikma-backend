package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.NextMin;
import ak.dev.nibras.app.appupdate.AppVersions.VersionPolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/** JDBC access to {@code app_version_policy} and {@code app_version_policy_audit} (change set 043). */
@Repository
public class VersionPolicyStore {

    /** One line of the audit trail. {@code before} is null for the first write of a platform; both are JSON text in the shape of section 6.1. */
    public record AuditRow(long id, String platform, OffsetDateTime changedAt, String changedBy, String before, String after) { }

    private static final String SELECT = "SELECT platform, latest, recommended, min_supported, blocked, next_min_version, next_min_after_ms, min_os, "
            + "rollout_percent, require_version_header, notes::text AS notes FROM app_version_policy WHERE platform = :platform";

    private final NamedParameterJdbcTemplate jdbc;

    public VersionPolicyStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<VersionPolicy> find(String platform) {
        return read(platform, false);
    }

    private Optional<VersionPolicy> read(String platform, boolean lock) {
        return jdbc.query(lock ? SELECT + " FOR UPDATE" : SELECT, new MapSqlParameterSource("platform", platform), (rs, i) -> {
            Array arr = rs.getArray("blocked");
            List<String> blocked = arr == null ? List.of() : stringList(arr);
            String nv = rs.getString("next_min_version");
            long na = rs.getLong("next_min_after_ms");
            NextMin next = nv == null ? null : new NextMin(nv, na);
            try {
                return new VersionPolicy(rs.getString("platform"), rs.getString("latest"), rs.getString("recommended"), rs.getString("min_supported"),
                        blocked, next, rs.getString("min_os"), rs.getInt("rollout_percent"), rs.getBoolean("require_version_header"),
                        PolicyJson.parseNotes(rs.getString("notes")));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("stored notes are not JSON", e);
            }
        }).stream().findFirst();
    }

    private static List<String> stringList(Array arr) {
        try {
            return List.of((String[]) arr.getArray());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Replaces the platform's row and writes the audit line, in ONE transaction. Returns the policy as it was before (empty for the first write).
     * The row is locked while it is read, so two admins saving at once leave an audit trail without gaps.
     */
    @Transactional
    public Optional<VersionPolicy> save(VersionPolicy p, String changedBy) {
        Optional<VersionPolicy> before = read(p.platform(), true);
        MapSqlParameterSource a = new MapSqlParameterSource()
                .addValue("platform", p.platform()).addValue("latest", p.latest()).addValue("recommended", p.recommended())
                .addValue("min_supported", p.minSupported()).addValue("blocked", p.blocked().toArray(String[]::new), java.sql.Types.ARRAY, "text")
                .addValue("next_v", p.nextMin() == null ? null : p.nextMin().version())
                .addValue("next_a", p.nextMin() == null ? null : p.nextMin().after(), java.sql.Types.BIGINT)
                .addValue("min_os", p.minOs()).addValue("rollout", p.rolloutPercent()).addValue("req", p.requireVersionHeader())
                .addValue("notes", notesJson(p)).addValue("by", changedBy);
        jdbc.update("INSERT INTO app_version_policy (platform, latest, recommended, min_supported, blocked, next_min_version, next_min_after_ms, min_os, "
                + "rollout_percent, require_version_header, notes, updated_by, updated_at) VALUES (:platform, :latest, :recommended, :min_supported, :blocked, "
                + ":next_v, :next_a, :min_os, :rollout, :req, CAST(:notes AS jsonb), :by, now()) "
                + "ON CONFLICT (platform) DO UPDATE SET latest = EXCLUDED.latest, recommended = EXCLUDED.recommended, min_supported = EXCLUDED.min_supported, "
                + "blocked = EXCLUDED.blocked, next_min_version = EXCLUDED.next_min_version, next_min_after_ms = EXCLUDED.next_min_after_ms, "
                + "min_os = EXCLUDED.min_os, rollout_percent = EXCLUDED.rollout_percent, require_version_header = EXCLUDED.require_version_header, "
                + "notes = EXCLUDED.notes, updated_by = EXCLUDED.updated_by, updated_at = now()", a);
        jdbc.update("INSERT INTO app_version_policy_audit (platform, changed_by, before, after) VALUES (:platform, :by, CAST(:before AS jsonb), CAST(:after AS jsonb))",
                new MapSqlParameterSource("platform", p.platform()).addValue("by", changedBy)
                        .addValue("before", before.map(PolicyJson::toJson).orElse(null)).addValue("after", PolicyJson.toJson(p)));
        return before;
    }

    private static String notesJson(VersionPolicy p) {
        try {
            return PolicyJson.MAPPER.writeValueAsString(p.notes());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public List<AuditRow> audit(String platform, int limit) {
        return jdbc.query("SELECT id, platform, changed_at, changed_by, before::text AS before, after::text AS after FROM app_version_policy_audit "
                        + "WHERE platform = :platform ORDER BY changed_at DESC, id DESC LIMIT :limit",
                new MapSqlParameterSource("platform", platform).addValue("limit", limit),
                (rs, i) -> new AuditRow(rs.getLong("id"), rs.getString("platform"), rs.getObject("changed_at", OffsetDateTime.class),
                        rs.getString("changed_by"), rs.getString("before"), rs.getString("after")));
    }
}
