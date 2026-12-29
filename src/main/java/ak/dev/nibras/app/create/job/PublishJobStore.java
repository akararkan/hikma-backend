package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.JobRow;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** JDBC access to {@code publish_jobs} and {@code publish_job_items}. Every update is a compare-and-set on the row version. */
@Repository
public class PublishJobStore {

    private final NamedParameterJdbcTemplate jdbc;

    public PublishJobStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    private static final String JOB_COLS = """
            id, user_id, kind, state, resume_state, idempotency_key, progress_pct, phase_pct, phase, paused_reason, fail_code,
            fail_hint, reason_code, target_kind, target_id, attempts, next_attempt_at, layout::text AS layout_json,
            payload::text AS payload_json, draft_id, version, created_at, updated_at, finished_at""";

    private static final RowMapper<JobRow> JOB = (rs, i) -> new JobRow(
            rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class), rs.getString("kind"),
            JobState.valueOf(rs.getString("state")), state(rs, "resume_state"), rs.getString("idempotency_key"),
            rs.getInt("progress_pct"), rs.getInt("phase_pct"), rs.getString("phase"), rs.getString("paused_reason"),
            rs.getString("fail_code"), rs.getString("fail_hint"), rs.getString("reason_code"), rs.getString("target_kind"),
            rs.getObject("target_id", UUID.class), rs.getInt("attempts"), instant(rs, "next_attempt_at"),
            rs.getString("layout_json"), rs.getString("payload_json"), rs.getObject("draft_id", UUID.class),
            rs.getInt("version"), instant(rs, "created_at"), instant(rs, "updated_at"), instant(rs, "finished_at"));

    private static final String ITEM_COLS = """
            id, job_id, position, media_kind, bytes_total, bytes_confirmed, state, upload_id, media_id, image_id, upload_session_id,
            content_hash, width, height, duration_ms, fit_mode, focal_x, focal_y, alt_text, compress_pct, fail_code""";

    private static final RowMapper<ItemRow> ITEM = (rs, i) -> new ItemRow(
            rs.getObject("id", UUID.class), rs.getObject("job_id", UUID.class), rs.getInt("position"), rs.getString("media_kind"),
            (Long) rs.getObject("bytes_total"), rs.getLong("bytes_confirmed"), rs.getString("state"), rs.getString("upload_id"),
            rs.getObject("media_id", UUID.class), rs.getObject("image_id", UUID.class), rs.getObject("upload_session_id", UUID.class),
            rs.getString("content_hash"), (Integer) rs.getObject("width"), (Integer) rs.getObject("height"),
            (Integer) rs.getObject("duration_ms"), rs.getString("fit_mode"), rs.getDouble("focal_x"), rs.getDouble("focal_y"),
            rs.getString("alt_text"), rs.getInt("compress_pct"), rs.getString("fail_code"));

    private static JobState state(ResultSet rs, String col) throws SQLException {
        String v = rs.getString(col);
        return v == null ? null : JobState.valueOf(v);
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant i) { return i == null ? null : Timestamp.from(i); }

    // ── create ────────────────────────────────────────────────────────────────

    /** @return true when the row was inserted, false when {@code (user_id, idempotency_key)} already exists */
    public boolean insertJob(JobRow j) {
        return jdbc.update("""
                INSERT INTO publish_jobs (id, user_id, kind, state, resume_state, idempotency_key, progress_pct, phase_pct, phase,
                    paused_reason, fail_code, fail_hint, reason_code, target_kind, target_id, attempts, next_attempt_at, layout,
                    payload, draft_id, version, created_at, updated_at, finished_at)
                VALUES (:id, :user, :kind, :state, :resume, :key, :pct, :phasePct, :phase, :paused, :fail, :hint, :reason, :tkind,
                    :target, :attempts, :next, CAST(:layout AS jsonb), CAST(:payload AS jsonb), :draft, 0, :created, :updated, :finished)
                ON CONFLICT ON CONSTRAINT uq_publish_jobs_user_key DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("id", j.id()).addValue("user", j.userId()).addValue("kind", j.kind()).addValue("state", j.state().name())
                .addValue("resume", j.resumeState() == null ? null : j.resumeState().name()).addValue("key", j.idempotencyKey())
                .addValue("pct", j.progressPct()).addValue("phasePct", j.phasePct()).addValue("phase", j.phase())
                .addValue("paused", j.pausedReason()).addValue("fail", j.failCode()).addValue("hint", j.failHint())
                .addValue("reason", j.reasonCode()).addValue("tkind", j.targetKind()).addValue("target", j.targetId())
                .addValue("attempts", j.attempts()).addValue("next", ts(j.nextAttemptAt())).addValue("layout", j.layoutJson())
                .addValue("payload", j.payloadJson() == null ? "{}" : j.payloadJson()).addValue("draft", j.draftId())
                .addValue("created", ts(j.createdAt())).addValue("updated", ts(j.updatedAt())).addValue("finished", ts(j.finishedAt()))) == 1;
    }

    public void insertItem(ItemRow it) {
        jdbc.update("""
                INSERT INTO publish_job_items (id, job_id, position, media_kind, bytes_total, bytes_confirmed, state, upload_id,
                    media_id, image_id, upload_session_id, content_hash, width, height, duration_ms, fit_mode, focal_x, focal_y,
                    alt_text, compress_pct, fail_code)
                VALUES (:id, :job, :pos, :kind, :total, :confirmed, :state, :upload, :media, :image, :session, :hash, :w, :h, :dur,
                    :fit, :fx, :fy, :alt, :compress, :fail)
                """, itemParams(it));
    }

    private static MapSqlParameterSource itemParams(ItemRow it) {
        return new MapSqlParameterSource()
                .addValue("id", it.id()).addValue("job", it.jobId()).addValue("pos", it.position()).addValue("kind", it.mediaKind())
                .addValue("total", it.bytesTotal()).addValue("confirmed", it.bytesConfirmed()).addValue("state", it.state())
                .addValue("upload", it.uploadId()).addValue("media", it.mediaId()).addValue("image", it.imageId())
                .addValue("session", it.uploadSessionId()).addValue("hash", it.contentHash()).addValue("w", it.width())
                .addValue("h", it.height()).addValue("dur", it.durationMs()).addValue("fit", it.fitMode())
                .addValue("fx", it.focalX()).addValue("fy", it.focalY()).addValue("alt", it.altText())
                .addValue("compress", it.compressPct()).addValue("fail", it.failCode());
    }

    // ── read ──────────────────────────────────────────────────────────────────

    public Optional<JobRow> find(UUID id) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE id = :id", new MapSqlParameterSource("id", id), JOB)
                .stream().findFirst();
    }

    /** The row, locked for the rest of the transaction, or empty when another worker holds it (SKIP LOCKED) or it is gone. */
    public Optional<JobRow> lockForAdvance(UUID id) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE id = :id FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("id", id), JOB).stream().findFirst();
    }

    /** The row, locked (waits). For user actions that must not interleave with the sweeper. */
    public Optional<JobRow> lock(UUID id) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", id), JOB).stream().findFirst();
    }

    public Optional<JobRow> findOwned(UUID id, UUID userId) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE id = :id AND user_id = :u",
                new MapSqlParameterSource("id", id).addValue("u", userId), JOB).stream().findFirst();
    }

    public Optional<JobRow> findByKey(UUID userId, String key) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE user_id = :u AND idempotency_key = :k",
                new MapSqlParameterSource("u", userId).addValue("k", key), JOB).stream().findFirst();
    }

    public List<ItemRow> items(UUID jobId) {
        return jdbc.query("SELECT " + ITEM_COLS + " FROM publish_job_items WHERE job_id = :id ORDER BY position",
                new MapSqlParameterSource("id", jobId), ITEM);
    }

    public Optional<ItemRow> item(UUID jobId, int position) {
        return jdbc.query("SELECT " + ITEM_COLS + " FROM publish_job_items WHERE job_id = :id AND position = :p",
                new MapSqlParameterSource("id", jobId).addValue("p", position), ITEM).stream().findFirst();
    }

    /** Newest first. {@code before} is the created_at of the last row of the previous page. */
    public List<JobRow> list(UUID userId, Collection<JobState> states, String kind, boolean activeOnly, Instant before, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + JOB_COLS + " FROM publish_jobs WHERE user_id = :u");
        MapSqlParameterSource p = new MapSqlParameterSource("u", userId).addValue("limit", limit);
        if (states != null && !states.isEmpty()) {
            sql.append(" AND state IN (:states)");
            p.addValue("states", states.stream().map(Enum::name).toList());
        }
        if (activeOnly) sql.append(" AND state NOT IN ('PUBLISHED','CANCELLED','REJECTED','FAILED_FINAL')");
        if (kind != null) { sql.append(" AND kind = :kind"); p.addValue("kind", kind); }
        if (before != null) { sql.append(" AND created_at < :before"); p.addValue("before", ts(before)); }
        sql.append(" ORDER BY created_at DESC LIMIT :limit");
        return jdbc.query(sql.toString(), p, JOB);
    }

    public int countActive(UUID userId, String kind) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM publish_jobs WHERE user_id = :u AND kind = :k
                   AND state NOT IN ('PUBLISHED','CANCELLED','REJECTED','FAILED_FINAL')
                """, new MapSqlParameterSource("u", userId).addValue("k", kind), Integer.class);
        return n == null ? 0 : n;
    }

    /** Jobs the server itself keeps moving: uploading, processing, waiting on moderation, or due an automatic retry. */
    public List<UUID> serverDrivenIds(int limit) {
        return jdbc.query("""
                SELECT id FROM publish_jobs
                 WHERE state IN ('UPLOADING','PROCESSING','MODERATION_PENDING')
                   AND (next_attempt_at IS NULL OR next_attempt_at <= now())
                 ORDER BY updated_at LIMIT :n
                """, new MapSqlParameterSource("n", limit), (rs, i) -> rs.getObject(1, UUID.class));
    }

    /** Zero-item jobs that were just created and still sit in PREPARING (text posts and text stories). */
    public List<UUID> readyToStartIds(int limit) {
        return jdbc.query("""
                SELECT j.id FROM publish_jobs j
                 WHERE j.state = 'PREPARING'
                   AND NOT EXISTS (SELECT 1 FROM publish_job_items i WHERE i.job_id = j.id)
                 ORDER BY j.created_at LIMIT :n
                """, new MapSqlParameterSource("n", limit), (rs, i) -> rs.getObject(1, UUID.class));
    }

    // ── update ────────────────────────────────────────────────────────────────

    /** Compare-and-set on {@code (id, version)}; the version is bumped. @return false when someone else changed the row first. */
    public boolean update(JobRow j) {
        return jdbc.update("""
                UPDATE publish_jobs SET state = :state, resume_state = :resume, progress_pct = :pct, phase_pct = :phasePct,
                       phase = :phase, paused_reason = :paused, fail_code = :fail, fail_hint = :hint, reason_code = :reason,
                       target_kind = :tkind, target_id = :target, attempts = :attempts, next_attempt_at = :next,
                       layout = CAST(:layout AS jsonb), payload = CAST(:payload AS jsonb), draft_id = :draft,
                       finished_at = :finished, updated_at = now(), version = version + 1
                 WHERE id = :id AND version = :version
                """, new MapSqlParameterSource()
                .addValue("id", j.id()).addValue("version", j.version()).addValue("state", j.state().name())
                .addValue("resume", j.resumeState() == null ? null : j.resumeState().name()).addValue("pct", j.progressPct())
                .addValue("phasePct", j.phasePct()).addValue("phase", j.phase()).addValue("paused", j.pausedReason())
                .addValue("fail", j.failCode()).addValue("hint", j.failHint()).addValue("reason", j.reasonCode())
                .addValue("tkind", j.targetKind()).addValue("target", j.targetId()).addValue("attempts", j.attempts())
                .addValue("next", ts(j.nextAttemptAt())).addValue("layout", j.layoutJson())
                .addValue("payload", j.payloadJson() == null ? "{}" : j.payloadJson()).addValue("draft", j.draftId())
                .addValue("finished", ts(j.finishedAt()))) == 1;
    }

    public void updateItem(ItemRow it) {
        jdbc.update("""
                UPDATE publish_job_items SET bytes_total = :total, bytes_confirmed = :confirmed, state = :state, upload_id = :upload,
                       media_id = :media, image_id = :image, upload_session_id = :session, content_hash = :hash, width = :w,
                       height = :h, duration_ms = :dur, fit_mode = :fit, focal_x = :fx, focal_y = :fy, alt_text = :alt,
                       compress_pct = :compress, fail_code = :fail
                 WHERE id = :id
                """, itemParams(it));
    }

    // ── cleanup ───────────────────────────────────────────────────────────────

    /** Cancelled or finally-failed jobs whose uploads are old enough to delete and not yet cleaned. */
    public List<JobRow> orphanCandidates(Instant finishedBefore, int limit) {
        return jdbc.query("SELECT " + JOB_COLS + " FROM publish_jobs WHERE state IN ('CANCELLED','FAILED_FINAL') "
                        + "AND target_id IS NULL AND orphans_cleaned_at IS NULL AND finished_at < :before "
                        + "ORDER BY finished_at LIMIT :n",
                new MapSqlParameterSource("before", ts(finishedBefore)).addValue("n", limit), JOB);
    }

    public void markOrphansCleaned(UUID id) {
        jdbc.update("UPDATE publish_jobs SET orphans_cleaned_at = now() WHERE id = :id", new MapSqlParameterSource("id", id));
    }

    public int deleteFinishedBefore(Instant before) {
        return jdbc.update("""
                DELETE FROM publish_jobs WHERE state IN ('PUBLISHED','CANCELLED','REJECTED','FAILED_FINAL')
                   AND finished_at < :before AND (orphans_cleaned_at IS NOT NULL OR state IN ('PUBLISHED','REJECTED'))
                """, new MapSqlParameterSource("before", ts(before)));
    }

    // ── account erasure ───────────────────────────────────────────────────────

    /** Items still holding uploads of a user's unfinished jobs (to purge their blobs before the rows go). */
    public List<UUID> assetIdsOfUser(UUID userId) {
        return jdbc.query("""
                SELECT DISTINCT COALESCE(i.media_id, i.image_id) FROM publish_job_items i JOIN publish_jobs j ON j.id = i.job_id
                 WHERE j.user_id = :u AND j.target_id IS NULL AND COALESCE(i.media_id, i.image_id) IS NOT NULL
                """, new MapSqlParameterSource("u", userId), (rs, i) -> rs.getObject(1, UUID.class));
    }

    public int deleteJobsOf(UUID userId) {
        return jdbc.update("DELETE FROM publish_jobs WHERE user_id = :u", new MapSqlParameterSource("u", userId));
    }

    public List<UUID> idsOf(Collection<JobRow> rows) {
        List<UUID> out = new ArrayList<>();
        for (JobRow r : rows) out.add(r.id());
        return out;
    }
}
