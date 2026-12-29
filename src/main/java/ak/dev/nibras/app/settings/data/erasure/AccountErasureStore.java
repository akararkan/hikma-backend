package ak.dev.nibras.app.settings.data.erasure;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Per (user, phase, step) status of an erasure in {@code account_erasure_steps}. The claim is one atomic UPDATE, so two
 * workers (or a worker and the sweeper) never run the same step at once; a RUNNING claim older than the stale window is
 * considered abandoned (crash) and may be re-claimed.
 */
@Component
public class AccountErasureStore {

    public enum Status { PENDING, RUNNING, RETRY, DONE, FAILED }

    public record Row(UUID userId, AccountErasure.Phase phase, String step, Status status, int attempts, String lastError) { }

    private final NamedParameterJdbcTemplate jdbc;

    public AccountErasureStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** (Re-)queues every step: new rows start PENDING; existing rows — finished or failed — are reset so the run repeats. */
    public void request(UUID user, AccountErasure.Phase phase, List<String> steps, String reason) {
        for (String s : steps) {
            jdbc.update("""
                    INSERT INTO account_erasure_steps (user_id, phase, step, status, attempts, reason, requested_at, updated_at)
                    VALUES (:u, :p, :s, 'PENDING', 0, :r, now(), now())
                    ON CONFLICT (user_id, phase, step) DO UPDATE
                       SET status = CASE WHEN account_erasure_steps.status = 'RUNNING' THEN 'RUNNING' ELSE 'PENDING' END,
                           attempts = CASE WHEN account_erasure_steps.status = 'RUNNING' THEN account_erasure_steps.attempts ELSE 0 END,
                           reason = :r, requested_at = now(), updated_at = now(), last_error = NULL
                    """, params(user, phase, s).addValue("r", trim(reason, 64)));
        }
    }

    /** Makes sure a row exists (a step added to the code after the request was made). Never resets an existing row. */
    public void ensure(UUID user, AccountErasure.Phase phase, String step) {
        jdbc.update("""
                INSERT INTO account_erasure_steps (user_id, phase, step, status, attempts, reason, requested_at, updated_at)
                VALUES (:u, :p, :s, 'PENDING', 0, 'late-step', now(), now()) ON CONFLICT (user_id, phase, step) DO NOTHING
                """, params(user, phase, step));
    }

    /** Atomic claim. Returns the new attempt number, or empty when the step is not claimable (done, failed, busy, exhausted). */
    public Optional<Integer> claim(UUID user, AccountErasure.Phase phase, String step, int maxAttempts, int staleMinutes) {
        List<Integer> r = jdbc.queryForList("""
                UPDATE account_erasure_steps SET status = 'RUNNING', attempts = attempts + 1, updated_at = now()
                 WHERE user_id = :u AND phase = :p AND step = :s AND attempts < :max
                   AND (status IN ('PENDING', 'RETRY')
                        OR (status = 'RUNNING' AND updated_at < now() - make_interval(mins => :stale)))
                RETURNING attempts
                """, params(user, phase, step).addValue("max", maxAttempts).addValue("stale", staleMinutes), Integer.class);
        return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
    }

    public void done(UUID user, AccountErasure.Phase phase, String step) {
        jdbc.update("UPDATE account_erasure_steps SET status = 'DONE', last_error = NULL, done_at = now(), updated_at = now() "
                + "WHERE user_id = :u AND phase = :p AND step = :s", params(user, phase, step));
    }

    /** Records a failure: RETRY while attempts remain, FAILED after the last one (alerted; an admin re-request resets it). */
    public Status failed(UUID user, AccountErasure.Phase phase, String step, int attempt, int maxAttempts, String error) {
        Status s = attempt >= maxAttempts ? Status.FAILED : Status.RETRY;
        jdbc.update("UPDATE account_erasure_steps SET status = :st, last_error = :e, updated_at = now() "
                + "WHERE user_id = :u AND phase = :p AND step = :s", params(user, phase, step).addValue("st", s.name()).addValue("e", trim(error, 500)));
        return s;
    }

    public Optional<Row> row(UUID user, AccountErasure.Phase phase, String step) {
        return rows(user).stream().filter(r -> r.phase() == phase && r.step().equals(step)).findFirst();
    }

    public List<Row> rows(UUID user) {
        return jdbc.query("SELECT user_id, phase, step, status, attempts, last_error FROM account_erasure_steps WHERE user_id = :u ORDER BY phase, step",
                Map.of("u", user), (rs, i) -> new Row(rs.getObject(1, UUID.class), AccountErasure.Phase.valueOf(rs.getString(2)), rs.getString(3),
                        Status.valueOf(rs.getString(4)), rs.getInt(5), rs.getString(6)));
    }

    /** Work the sweeper should (re-)queue: pending / retrying rows not touched for a while, and abandoned RUNNING claims. */
    public List<Map.Entry<UUID, AccountErasure.Phase>> due(int idleMinutes, int staleMinutes, int limit) {
        return jdbc.query("""
                SELECT DISTINCT user_id, phase FROM account_erasure_steps
                 WHERE (status IN ('PENDING', 'RETRY') AND updated_at < now() - make_interval(mins => :idle))
                    OR (status = 'RUNNING' AND updated_at < now() - make_interval(mins => :stale))
                 LIMIT :n
                """, new MapSqlParameterSource("idle", idleMinutes).addValue("stale", staleMinutes).addValue("n", limit),
                (rs, i) -> Map.entry(rs.getObject(1, UUID.class), AccountErasure.Phase.valueOf(rs.getString(2))));
    }

    /** One line per (user, phase) that is not fully DONE, worst first — the admin's "erasures needing attention" list. */
    public record OpenRun(UUID userId, AccountErasure.Phase phase, int steps, int done, int failed, int retrying,
                          int pending, int running, String lastError, java.time.OffsetDateTime updatedAt) { }

    public List<OpenRun> openRuns(int limit) {
        return jdbc.query("""
                SELECT user_id, phase, count(*) AS steps,
                       count(*) FILTER (WHERE status = 'DONE')    AS done,
                       count(*) FILTER (WHERE status = 'FAILED')  AS failed,
                       count(*) FILTER (WHERE status = 'RETRY')   AS retrying,
                       count(*) FILTER (WHERE status = 'PENDING') AS pending,
                       count(*) FILTER (WHERE status = 'RUNNING') AS running,
                       (array_agg(last_error ORDER BY updated_at DESC) FILTER (WHERE last_error IS NOT NULL))[1] AS last_error,
                       max(updated_at) AS updated_at
                  FROM account_erasure_steps
                 GROUP BY user_id, phase
                HAVING count(*) FILTER (WHERE status <> 'DONE') > 0
                 ORDER BY count(*) FILTER (WHERE status = 'FAILED') DESC, max(updated_at) ASC
                 LIMIT :n
                """, Map.of("n", Math.max(1, Math.min(limit, 500))),
                (rs, i) -> new OpenRun(rs.getObject(1, UUID.class), AccountErasure.Phase.valueOf(rs.getString(2)),
                        rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8),
                        trim(rs.getString(9), 500), rs.getObject(10, java.time.OffsetDateTime.class)));
    }

    /** Counts by status, for the admin / metrics view. */
    public Map<String, Long> counts() {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        for (Status s : Status.values()) out.put(s.name(), 0L);
        jdbc.query("SELECT status, count(*) FROM account_erasure_steps GROUP BY status", Map.of(),
                rs -> { out.put(rs.getString(1), rs.getLong(2)); });
        return out;
    }

    private static MapSqlParameterSource params(UUID user, AccountErasure.Phase phase, String step) {
        return new MapSqlParameterSource("u", user).addValue("p", phase.name()).addValue("s", step);
    }

    private static String trim(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}
