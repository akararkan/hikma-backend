package ak.dev.nibras.app.chat.extras;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** BF1: {@code chat_maintenance_jobs} — resumable, throttled admin jobs (first kind: SEARCH_REINDEX). */
@Component
public class ChatMaintenanceJobs {

    public static final String SEARCH_REINDEX = "SEARCH_REINDEX";

    public record Job(UUID id, String kind, String status, String cursor, long processed, long failed, int perSecond,
                      UUID startedBy, String error, Instant createdAt, Instant updatedAt, Instant finishedAt) {}

    private static final RowMapper<Job> MAP = (rs, i) -> new Job(
            rs.getObject("id", UUID.class), rs.getString("kind"), rs.getString("status"), rs.getString("cursor_text"),
            rs.getLong("processed"), rs.getLong("failed"), rs.getInt("per_second"), rs.getObject("started_by", UUID.class),
            rs.getString("error"), t(rs.getObject("created_at", OffsetDateTime.class)),
            t(rs.getObject("updated_at", OffsetDateTime.class)), t(rs.getObject("finished_at", OffsetDateTime.class)));

    private static Instant t(OffsetDateTime o) { return o == null ? null : o.toInstant(); }

    private final NamedParameterJdbcTemplate jdbc;

    public ChatMaintenanceJobs(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** Starts a job; empty when one of this kind is already RUNNING or PAUSED (partial unique index). */
    public Optional<Job> start(String kind, UUID startedBy, int perSecond) {
        UUID id = UUID.randomUUID();
        // ON CONFLICT (any unique index — here the partial one on live jobs) instead of catching the violation, so a
        // refused start never aborts a surrounding transaction.
        int n = jdbc.update("""
                INSERT INTO chat_maintenance_jobs (id, kind, status, per_second, started_by) VALUES (:id, :k, 'RUNNING', :ps, :by)
                ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource("id", id).addValue("k", kind).addValue("ps", perSecond).addValue("by", startedBy));
        return n == 0 ? Optional.empty() : find(id);
    }

    public Optional<Job> find(UUID id) {
        List<Job> l = jdbc.query("SELECT * FROM chat_maintenance_jobs WHERE id = :id", new MapSqlParameterSource("id", id), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public List<Job> recent(String kind, int limit) {
        return jdbc.query("SELECT * FROM chat_maintenance_jobs WHERE kind = :k ORDER BY created_at DESC LIMIT :n",
                new MapSqlParameterSource("k", kind).addValue("n", limit), MAP);
    }

    /**
     * Takes the RUNNING job of {@code kind} for one batch: succeeds for exactly one instance at a time ({@code lease_until},
     * migration changeSet 020-chat-maintenance-jobs-lease).
     */
    public Optional<Job> leaseRunning(String kind, int leaseSeconds) {
        List<Job> l = jdbc.query("""
                UPDATE chat_maintenance_jobs SET lease_until = clock_timestamp() + make_interval(secs => :lease), updated_at = now()
                WHERE id = (SELECT id FROM chat_maintenance_jobs WHERE kind = :k AND status = 'RUNNING'
                            AND (lease_until IS NULL OR lease_until < clock_timestamp()) ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING *
                """, new MapSqlParameterSource("k", kind).addValue("lease", leaseSeconds), MAP);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    /**
     * Records progress of one batch; the cursor is the resume point. The throttle is applied through the lease: the
     * next batch may start only {@code pauseMillis} from now (no thread ever sleeps).
     */
    public void progress(UUID id, String cursor, long processedDelta, long failedDelta, long pauseMillis) {
        jdbc.update("""
                UPDATE chat_maintenance_jobs SET cursor_text = :c, processed = processed + :p, failed = failed + :f,
                       error = NULL, lease_until = CASE WHEN :pause > 0 THEN clock_timestamp() + make_interval(secs => :pause) END,
                       updated_at = now()
                WHERE id = :id AND status = 'RUNNING'
                """, new MapSqlParameterSource("id", id).addValue("c", cursor).addValue("p", processedDelta)
                .addValue("f", failedDelta).addValue("pause", Math.max(0, pauseMillis) / 1000.0));
    }

    /** A failed batch: keep the cursor, record why, retry on a later tick (the lease expires normally). */
    public void batchFailed(UUID id, String error) {
        jdbc.update("UPDATE chat_maintenance_jobs SET error = :e, lease_until = clock_timestamp() + interval '30 seconds', updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("e", error == null ? null : error.substring(0, Math.min(error.length(), 1000))));
    }

    public boolean finish(UUID id, String status) {
        return jdbc.update("""
                UPDATE chat_maintenance_jobs SET status = :s, finished_at = now(), lease_until = NULL, updated_at = now() WHERE id = :id AND status IN ('RUNNING', 'PAUSED')
                """, new MapSqlParameterSource("id", id).addValue("s", status)) > 0;
    }

    public boolean setStatus(UUID id, String from, String to) {
        return jdbc.update("""
                UPDATE chat_maintenance_jobs SET status = :to, lease_until = NULL, updated_at = now() WHERE id = :id AND status = :from
                """, new MapSqlParameterSource("id", id).addValue("from", from).addValue("to", to)) > 0;
    }

    public boolean setRate(UUID id, int perSecond) {
        return jdbc.update("UPDATE chat_maintenance_jobs SET per_second = :ps WHERE id = :id AND status IN ('RUNNING', 'PAUSED')",
                new MapSqlParameterSource("id", id).addValue("ps", perSecond)) > 0;
    }
}
