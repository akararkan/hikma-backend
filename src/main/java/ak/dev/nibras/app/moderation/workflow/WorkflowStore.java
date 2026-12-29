package ak.dev.nibras.app.moderation.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Plain JDBC for the workflow tables of migration 013 ({@code moderation_jobs}, {@code moderation_outbox},
 * {@code moderation_actions}) and the workflow columns of {@code media_moderation}. Scores and decisions only.
 */
@Repository
public class WorkflowStore {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public WorkflowStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    // ── records ──────────────────────────────────────────────────────────

    public record WRow(UUID assetId, UUID ownerId, String surface, String kind, boolean enforcing, boolean workflow,
                       WorkflowStatus status, String state, int jobVersion, int attempts, String lastError, int revision,
                       String publicReason, String decisionReason, String appealStatus, String appealText,
                       OffsetDateTime appealAt, String appealedDecision, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                       OffsetDateTime scannedAt, OffsetDateTime decidedAt, String decidedBy, UUID caseId,
                       Integer fusionVersion, Boolean modelsAgree, List<String> categories, OffsetDateTime purgeAfter,
                       String fusionResult, String coverage) {}

    public record Job(long id, UUID assetId, int version, String kind, String status, int attempts, String claimedBy,
                      OffsetDateTime claimedAt, String lastError) {}

    public record OutboxRow(long id, UUID aggregateId, String eventType, String payload, int attempts) {}

    public record Action(long id, UUID assetId, OffsetDateTime at, String actorType, String actor, UUID actorId, String action,
                         String fromStatus, String toStatus, String reason, String modelVersion, Integer thresholdVersion,
                         String scores, String detail) {}

    private final RowMapper<WRow> rowMapper = (rs, i) -> {
        String gate = rs.getString("state");
        WorkflowStatus st = WorkflowStatus.parse(rs.getString("workflow_status"));
        boolean wf = rs.getBoolean("workflow");
        return new WRow(rs.getObject("asset_id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getString("surface"),
                rs.getString("kind"), rs.getBoolean("enforcing"), wf, st != null ? st : WorkflowStatus.fromGate(gate), gate,
                rs.getInt("job_version"), rs.getInt("attempts"), rs.getString("last_error"), rs.getInt("revision"),
                rs.getString("public_reason"), rs.getString("decision_reason"), rs.getString("appeal_status"),
                rs.getString("appeal_text"), rs.getObject("appeal_at", OffsetDateTime.class), rs.getString("appealed_decision"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("scanned_at", OffsetDateTime.class), rs.getObject("decided_at", OffsetDateTime.class),
                rs.getString("decided_by"), rs.getObject("case_id", UUID.class), (Integer) rs.getObject("fusion_version", Integer.class),
                (Boolean) rs.getObject("models_agree", Boolean.class), textArray(rs, "categories"),
                rs.getObject("purge_after", OffsetDateTime.class), rs.getString("fusion_result"), rs.getString("coverage"));
    };

    private static List<String> textArray(ResultSet rs, String col) throws SQLException {
        java.sql.Array a = rs.getArray(col);
        if (a == null) return List.of();
        Object[] v = (Object[]) a.getArray();
        List<String> out = new ArrayList<>(v.length);
        for (Object o : v) out.add(String.valueOf(o));
        return out;
    }

    private String json(Object o) {
        if (o == null) return null;
        try { return mapper.writeValueAsString(o); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    // ── asset rows ───────────────────────────────────────────────────────

    public Optional<WRow> find(UUID assetId) {
        return jdbc.query("SELECT * FROM media_moderation WHERE asset_id = :id", Map.of("id", assetId), rowMapper).stream().findFirst();
    }

    /**
     * Enrols an asset into the workflow. A row created earlier by the second-opinion layer (still undecided) is adopted;
     * a decided or already-workflow row is left alone.
     *
     * @return true when this call created or adopted the row (and therefore must queue the first job)
     */
    public boolean enrol(UUID assetId, UUID ownerId, String surface, String kind, boolean enforcing, Double firstScore, String modeLabel) {
        return jdbc.update("""
                INSERT INTO media_moderation (asset_id, owner_id, surface, kind, mode, enforcing, hold_required, reported, state,
                                              first_model_score, workflow, workflow_status, job_version, execution_plan)
                VALUES (:id, :owner, :surface, :kind, :mode, :enf, :enf, false, 'PENDING', :first, true, 'PENDING_SCAN', 1,
                        CAST('{"reason":"WORKFLOW"}' AS jsonb))
                ON CONFLICT (asset_id) DO UPDATE SET workflow = true, workflow_status = 'PENDING_SCAN', enforcing = :enf,
                       hold_required = :enf, mode = :mode, job_version = 1, updated_at = now(), revision = media_moderation.revision + 1
                WHERE media_moderation.workflow = false AND media_moderation.state = 'PENDING' AND media_moderation.scanned_at IS NULL""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("owner", ownerId).addValue("surface", surface)
                        .addValue("kind", kind).addValue("enf", enforcing).addValue("first", firstScore).addValue("mode", modeLabel)) > 0;
    }

    /**
     * Compare-and-set of the workflow status. Also moves the proxy's hold state, so the two can never disagree.
     *
     * @param expectedRevision optimistic lock for human decisions; null = no revision check (automatic transitions)
     * @return rows changed (0 = the row was not in an expected status / revision)
     */
    public int cas(UUID assetId, Collection<WorkflowStatus> from, WorkflowStatus to, Integer expectedRevision,
                   String publicReason, String reason, String by, boolean decided, int rejectedRetentionDays) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("id", assetId)
                .addValue("from", from.stream().map(Enum::name).toList()).addValue("to", to.name()).addValue("gate", to.gate())
                .addValue("pr", publicReason).addValue("reason", reason).addValue("by", by).addValue("decided", decided)
                .addValue("ret", rejectedRetentionDays);
        String revisionClause = "";
        if (expectedRevision != null) { revisionClause = " AND revision = :rev"; p.addValue("rev", expectedRevision); }
        return jdbc.update("""
                UPDATE media_moderation SET workflow_status = :to, state = :gate,
                       hold_required = (:gate = 'PENDING' AND enforcing),
                       public_reason = :pr, decision_reason = COALESCE(:reason, decision_reason),
                       revision = revision + 1, updated_at = now(),
                       decided_at = CASE WHEN :decided THEN now() ELSE decided_at END,
                       decided_by = CASE WHEN :decided THEN :by ELSE decided_by END,
                       purge_after = CASE WHEN :to = 'REJECTED' AND :ret > 0 THEN now() + make_interval(days => :ret)
                                          WHEN :to = 'APPROVED' THEN NULL ELSE purge_after END,
                       last_error = CASE WHEN :to IN ('APPROVED','REJECTED','REVIEW') THEN NULL ELSE last_error END
                WHERE asset_id = :id AND workflow = true AND workflow_status IN (:from)""" + revisionClause, p);
    }

    /** After {@code MediaModerationStore.markScanned} wrote the fusion fields: stamp the workflow columns to match. */
    public void stampScanned(UUID assetId, WorkflowStatus status, String publicReason, String reason, int rejectedRetentionDays) {
        jdbc.update("""
                UPDATE media_moderation SET workflow_status = :to, public_reason = :pr, decision_reason = :reason,
                       purge_after = CASE WHEN :to = 'REJECTED' AND :ret > 0 THEN now() + make_interval(days => :ret) ELSE NULL END,
                       hold_required = false
                WHERE asset_id = :id AND workflow = true""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("to", status.name()).addValue("pr", publicReason)
                        .addValue("reason", reason).addValue("ret", rejectedRetentionDays));
    }

    public void bumpAttempt(UUID assetId, String error) {
        jdbc.update("UPDATE media_moderation SET attempts = attempts + 1, last_error = :e, updated_at = now() WHERE asset_id = :id",
                new MapSqlParameterSource().addValue("id", assetId).addValue("e", cut(error, 500)));
    }

    public int setJobVersion(UUID assetId, int version) {
        return jdbc.update("UPDATE media_moderation SET job_version = :v, attempts = 0, last_error = NULL, updated_at = now() WHERE asset_id = :id",
                Map.of("id", assetId, "v", version));
    }

    /** Newer than the cutoff (or no cutoff recorded) = a post-cutoff asset. Pure, unit-tested. */
    public static boolean isNewerThan(java.time.LocalDateTime created, java.time.Instant cutoff) {
        if (created == null) return false;                       // unknown asset: not ours to hide
        if (cutoff == null) return true;                         // ENFORCE refuses to start without a cutoff; be safe anyway
        return !created.atZone(java.time.ZoneId.systemDefault()).toInstant().isBefore(cutoff);
    }

    /** An asset that exists, is newer than the cutoff, and has no moderation row at all: the workflow never saw it. */
    public boolean isNewUnenrolled(UUID assetId, java.time.Instant cutoff) {
        return assetCreatedAt(assetId).map(c -> isNewerThan(c, cutoff)).orElse(false);
    }

    /** When did the asset itself come into being (for the grandfather rule)? */
    public Optional<java.time.LocalDateTime> assetCreatedAt(UUID assetId) {
        return jdbc.query("SELECT created_at FROM media_assets WHERE id = :id", Map.of("id", assetId),
                (rs, i) -> rs.getObject(1, java.time.LocalDateTime.class)).stream().findFirst();
    }

    // ── appeals ──────────────────────────────────────────────────────────

    /** @return rows changed (0 = not REJECTED, window closed, or an appeal already exists) */
    public int openAppeal(UUID assetId, UUID ownerId, String text, int windowDays) {
        return jdbc.update("""
                UPDATE media_moderation SET appeal_status = 'OPEN', appeal_text = :t, appeal_at = now(), appealed_decision = workflow_status,
                       revision = revision + 1, updated_at = now()
                WHERE asset_id = :id AND owner_id = :owner AND workflow = true AND workflow_status IN ('REJECTED','REVIEW')
                  AND appeal_status = 'NONE' AND COALESCE(decided_at, updated_at) > now() - make_interval(days => :w)""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("owner", ownerId).addValue("t", text).addValue("w", windowDays));
    }

    public int resolveAppeal(UUID assetId, boolean overturned, String by) {
        return jdbc.update("""
                UPDATE media_moderation SET appeal_status = :s, appeal_resolved_at = now(), appeal_resolved_by = :by,
                       revision = revision + 1, updated_at = now()
                WHERE asset_id = :id AND appeal_status = 'OPEN'""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("s", overturned ? "OVERTURNED" : "UPHELD").addValue("by", by));
    }

    // ── jobs ─────────────────────────────────────────────────────────────

    public void ensureJob(UUID assetId, int version, String kind) {
        jdbc.update("INSERT INTO moderation_jobs (asset_id, job_version, kind, status) VALUES (:a, :v, :k, 'QUEUED') ON CONFLICT (asset_id, job_version) DO NOTHING",
                Map.of("a", assetId, "v", version, "k", kind));
    }

    /** New version for a manual retry / rescan; older unfinished versions are SUPERSEDED so a stale message can never run. */
    public int newJobVersion(UUID assetId, String kind) {
        Integer next = jdbc.queryForObject("SELECT COALESCE(MAX(job_version), 0) + 1 FROM moderation_jobs WHERE asset_id = :a", Map.of("a", assetId), Integer.class);
        int v = next == null ? 1 : next;
        jdbc.update("UPDATE moderation_jobs SET status = 'SUPERSEDED', finished_at = now() WHERE asset_id = :a AND job_version < :v AND status IN ('QUEUED','RUNNING')",
                Map.of("a", assetId, "v", v));
        ensureJob(assetId, v, kind);
        return v;
    }

    /**
     * The exactly-once gate: only one caller gets {@code true}. A job is claimable when QUEUED, or RUNNING with a claim
     * older than {@code staleMinutes} (its worker died).
     */
    public boolean claimJob(UUID assetId, int version, String workerId, int staleMinutes) {
        return jdbc.update("""
                UPDATE moderation_jobs SET status = 'RUNNING', claimed_by = :w, claimed_at = now(), attempts = attempts + 1,
                       started_at = COALESCE(started_at, now())
                WHERE asset_id = :a AND job_version = :v
                  AND (status = 'QUEUED' OR (status = 'RUNNING' AND claimed_at < now() - make_interval(mins => :stale)))""",
                new MapSqlParameterSource().addValue("a", assetId).addValue("v", version).addValue("w", workerId).addValue("stale", staleMinutes)) > 0;
    }

    public void finishJob(UUID assetId, int version, String status, String error) {
        jdbc.update("UPDATE moderation_jobs SET status = :s, finished_at = now(), last_error = :e WHERE asset_id = :a AND job_version = :v",
                new MapSqlParameterSource().addValue("a", assetId).addValue("v", version).addValue("s", status).addValue("e", cut(error, 500)));
    }

    public void releaseJob(UUID assetId, int version, String error, OffsetDateTime nextAttemptAt) {
        jdbc.update("UPDATE moderation_jobs SET status = 'QUEUED', last_error = :e, next_attempt_at = :n, claimed_at = NULL WHERE asset_id = :a AND job_version = :v",
                new MapSqlParameterSource().addValue("a", assetId).addValue("v", version).addValue("e", cut(error, 500)).addValue("n", nextAttemptAt));
    }

    public Optional<Job> job(UUID assetId, int version) {
        return jdbc.query("SELECT * FROM moderation_jobs WHERE asset_id = :a AND job_version = :v", Map.of("a", assetId, "v", version), jobMapper).stream().findFirst();
    }

    public List<Job> jobs(UUID assetId) {
        return jdbc.query("SELECT * FROM moderation_jobs WHERE asset_id = :a ORDER BY job_version", Map.of("a", assetId), jobMapper);
    }

    /** QUEUED jobs that have waited longer than {@code minutes} (a message may have been lost) — the sweeper re-queues them. */
    public List<Job> staleQueued(int minutes, int limit) {
        return jdbc.query("SELECT * FROM moderation_jobs WHERE status = 'QUEUED' AND COALESCE(next_attempt_at, created_at) < now() - make_interval(mins => :m) ORDER BY created_at LIMIT :l",
                Map.of("m", minutes, "l", limit), jobMapper);
    }

    public List<Job> stuckJobs(int minutes, int limit) {
        return jdbc.query("SELECT * FROM moderation_jobs WHERE status = 'RUNNING' AND claimed_at < now() - make_interval(mins => :m) ORDER BY claimed_at LIMIT :l",
                Map.of("m", minutes, "l", limit), jobMapper);
    }

    private final RowMapper<Job> jobMapper = (rs, i) -> new Job(rs.getLong("id"), rs.getObject("asset_id", UUID.class), rs.getInt("job_version"),
            rs.getString("kind"), rs.getString("status"), rs.getInt("attempts"), rs.getString("claimed_by"),
            rs.getObject("claimed_at", OffsetDateTime.class), rs.getString("last_error"));

    // ── outbox ───────────────────────────────────────────────────────────

    public void enqueue(UUID assetId, String eventType, Object payload, OffsetDateTime availableAt) {
        jdbc.update("INSERT INTO moderation_outbox (aggregate_id, event_type, payload, available_at) VALUES (:a, :t, CAST(:p AS jsonb), COALESCE(:at, now()))",
                new MapSqlParameterSource().addValue("a", assetId).addValue("t", eventType).addValue("p", json(payload)).addValue("at", availableAt));
    }

    /** Must run inside a transaction: the row locks live until it ends, which is what keeps two relays apart. */
    public List<OutboxRow> lockDue(int limit) {
        return jdbc.query("""
                SELECT id, aggregate_id, event_type, payload::text AS payload, attempts FROM moderation_outbox
                WHERE sent_at IS NULL AND available_at <= now() ORDER BY available_at, id LIMIT :l FOR UPDATE SKIP LOCKED""",
                Map.of("l", limit), (rs, i) -> new OutboxRow(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4), rs.getInt(5)));
    }

    public void markSent(long id) {
        jdbc.update("UPDATE moderation_outbox SET sent_at = now(), attempts = attempts + 1, last_error = NULL WHERE id = :id", Map.of("id", id));
    }

    public void markOutboxFailed(long id, String error, OffsetDateTime nextAt) {
        jdbc.update("UPDATE moderation_outbox SET attempts = attempts + 1, last_error = :e, available_at = :n WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("e", cut(error, 500)).addValue("n", nextAt));
    }

    public long outboxBacklog() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM moderation_outbox WHERE sent_at IS NULL", Map.of(), Long.class);
        return n == null ? 0 : n;
    }

    public long oldestDueOutboxSeconds() {
        Long n = jdbc.queryForObject("SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(available_at))), 0)::bigint FROM moderation_outbox WHERE sent_at IS NULL AND available_at <= now()",
                Map.of(), Long.class);
        return n == null ? 0 : n;
    }

    public int purgeSentOutbox(int days) {
        return jdbc.update("DELETE FROM moderation_outbox WHERE sent_at IS NOT NULL AND sent_at < now() - make_interval(days => :d)", Map.of("d", days));
    }

    public boolean hasUnsentScan(UUID assetId, int version) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM moderation_outbox WHERE aggregate_id = :a AND sent_at IS NULL
                  AND (payload->>'jobVersion')::int = :v""", Map.of("a", assetId, "v", version), Integer.class);
        return n != null && n > 0;
    }

    // ── actions (append-only audit) ──────────────────────────────────────

    public void action(UUID assetId, String actorType, String actor, UUID actorId, String action, String from, String to,
                       String reason, String modelVersion, Integer thresholdVersion, Object scores, Object detail) {
        jdbc.update("""
                INSERT INTO moderation_actions (asset_id, actor_type, actor, actor_id, action, from_status, to_status, reason,
                                                model_version, threshold_version, scores, detail)
                VALUES (:a, :at, :actor, :aid, :action, :from, :to, :reason, :mv, :tv, CAST(:scores AS jsonb), CAST(:detail AS jsonb))""",
                new MapSqlParameterSource().addValue("a", assetId).addValue("at", actorType).addValue("actor", cut(actor, 64))
                        .addValue("aid", actorId).addValue("action", action).addValue("from", from).addValue("to", to)
                        .addValue("reason", reason).addValue("mv", cut(modelVersion, 128)).addValue("tv", thresholdVersion)
                        .addValue("scores", json(scores)).addValue("detail", json(detail)));
    }

    public List<Action> timeline(UUID assetId) {
        return jdbc.query("SELECT id, asset_id, at, actor_type, actor, actor_id, action, from_status, to_status, reason, model_version, threshold_version, scores::text AS scores, detail::text AS detail FROM moderation_actions WHERE asset_id = :a ORDER BY id",
                Map.of("a", assetId), (rs, i) -> new Action(rs.getLong("id"), rs.getObject("asset_id", UUID.class), rs.getObject("at", OffsetDateTime.class),
                        rs.getString("actor_type"), rs.getString("actor"), rs.getObject("actor_id", UUID.class), rs.getString("action"),
                        rs.getString("from_status"), rs.getString("to_status"), rs.getString("reason"), rs.getString("model_version"),
                        (Integer) rs.getObject("threshold_version", Integer.class), rs.getString("scores"), rs.getString("detail")));
    }

    public int purgeActionsOlderThan(int days) {
        jdbc.getJdbcTemplate().queryForObject("SELECT set_config('nibras.moderation.allow_purge', 'on', true)", String.class);
        return jdbc.update("DELETE FROM moderation_actions WHERE at < now() - make_interval(days => :d)", Map.of("d", days));
    }

    // ── admin queries ────────────────────────────────────────────────────

    public record ListFilter(String status, String category, String surface, Boolean modelsAgree, String appeal, Integer olderThanMinutes) {}

    public List<WRow> list(ListFilter f, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT m.* FROM media_moderation m WHERE m.workflow = true");
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("limit", limit).addValue("offset", offset);
        if (f.status() != null) { sql.append(" AND m.workflow_status = :status"); p.addValue("status", f.status()); }
        if (f.surface() != null) { sql.append(" AND m.surface = :surface"); p.addValue("surface", f.surface()); }
        if (f.category() != null) { sql.append(" AND :cat = ANY(m.categories)"); p.addValue("cat", f.category()); }
        if (f.modelsAgree() != null) { sql.append(" AND m.models_agree = :agree"); p.addValue("agree", f.modelsAgree()); }
        if (f.appeal() != null) { sql.append(" AND m.appeal_status = :appeal"); p.addValue("appeal", f.appeal()); }
        if (f.olderThanMinutes() != null) { sql.append(" AND m.updated_at < now() - make_interval(mins => :age)"); p.addValue("age", f.olderThanMinutes()); }
        sql.append(" ORDER BY CASE WHEN m.appeal_status = 'OPEN' THEN 0 WHEN m.workflow_status = 'REVIEW' THEN 1 WHEN m.workflow_status = 'SCAN_FAILED' THEN 2 ELSE 3 END, m.updated_at DESC LIMIT :limit OFFSET :offset");
        return jdbc.query(sql.toString(), p, rowMapper);
    }

    public long count(ListFilter f) {
        StringBuilder sql = new StringBuilder("SELECT count(*) FROM media_moderation m WHERE m.workflow = true");
        MapSqlParameterSource p = new MapSqlParameterSource();
        if (f.status() != null) { sql.append(" AND m.workflow_status = :status"); p.addValue("status", f.status()); }
        if (f.surface() != null) { sql.append(" AND m.surface = :surface"); p.addValue("surface", f.surface()); }
        if (f.category() != null) { sql.append(" AND :cat = ANY(m.categories)"); p.addValue("cat", f.category()); }
        if (f.modelsAgree() != null) { sql.append(" AND m.models_agree = :agree"); p.addValue("agree", f.modelsAgree()); }
        if (f.appeal() != null) { sql.append(" AND m.appeal_status = :appeal"); p.addValue("appeal", f.appeal()); }
        if (f.olderThanMinutes() != null) { sql.append(" AND m.updated_at < now() - make_interval(mins => :age)"); p.addValue("age", f.olderThanMinutes()); }
        Long n = jdbc.queryForObject(sql.toString(), p, Long.class);
        return n == null ? 0 : n;
    }

    /** Rows for the sweeper's "assets with no workflow row" self-heal and the grandfather backfill. */
    public List<UUID> assetsWithoutRow(java.time.LocalDateTime createdAtOrAfter, int limit) {
        return jdbc.query("""
                SELECT a.id FROM media_assets a WHERE a.created_at >= :since
                  AND NOT EXISTS (SELECT 1 FROM media_moderation m WHERE m.asset_id = a.id)
                ORDER BY a.created_at LIMIT :l""", new MapSqlParameterSource().addValue("since", createdAtOrAfter).addValue("l", limit),
                (rs, i) -> rs.getObject(1, UUID.class));
    }

    /** Legacy assets → APPROVED rows (so the status API and stats treat everything uniformly). Idempotent. */
    public int grandfather(java.time.LocalDateTime before, int limit) {
        return jdbc.update("""
                INSERT INTO media_moderation (asset_id, owner_id, surface, kind, mode, enforcing, hold_required, state, workflow,
                                              workflow_status, scanned_at, decided_at, decided_by, public_reason)
                SELECT a.id, a.owner_id, 'legacy', CASE a.type WHEN 'IMAGE' THEN 'IMAGE' WHEN 'AUDIO' THEN 'AUDIO' WHEN 'DOCUMENT' THEN 'FILE' ELSE 'VIDEO' END,
                       'WF_GRANDFATHER', false, false, 'APPROVED', true, 'APPROVED', now(), now(), 'grandfather', 'APPROVED'
                FROM media_assets a
                WHERE a.created_at < :before AND NOT EXISTS (SELECT 1 FROM media_moderation m WHERE m.asset_id = a.id)
                LIMIT :l ON CONFLICT (asset_id) DO NOTHING""",
                new MapSqlParameterSource().addValue("before", before).addValue("l", limit));
    }

    public void clearPurge(UUID assetId) {
        jdbc.update("UPDATE media_moderation SET purge_after = NULL WHERE asset_id = :id", Map.of("id", assetId));
    }

    public long countByStatus(String status) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM media_moderation WHERE workflow AND workflow_status = :s", Map.of("s", status), Long.class);
        return n == null ? 0 : n;
    }

    /** Rejected rows whose retention has run out. */
    public List<UUID> purgeDue(int limit) {
        return jdbc.query("SELECT asset_id FROM media_moderation WHERE workflow AND workflow_status = 'REJECTED' AND purge_after IS NOT NULL AND purge_after < now() AND appeal_status <> 'OPEN' LIMIT :l",
                Map.of("l", limit), (rs, i) -> rs.getObject(1, UUID.class));
    }

    // ── measurement ──────────────────────────────────────────────────────

    /**
     * Measured, never invented: only items a person has actually reviewed count. {@code overturnRate = overturned / reviewed}
     * among system-flagged items. It says nothing about harmful content the system approved (false negatives), and it is
     * small-number noise until there is real traffic.
     */
    public Map<String, Object> falsePositiveStats(int days) {
        MapSqlParameterSource p = new MapSqlParameterSource("d", days);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowDays", days);
        out.put("bySurfaceAndThreshold", jdbc.query("""
                SELECT surface, auto_status, threshold_version, count(*) AS flagged,
                       count(*) FILTER (WHERE human_action IS NOT NULL) AS reviewed,
                       count(*) FILTER (WHERE overturned) AS overturned, count(*) FILTER (WHERE confirmed) AS confirmed
                FROM moderation_decision_outcomes
                WHERE auto_status IN ('REVIEW','REJECTED') AND auto_at > now() - make_interval(days => :d)
                GROUP BY surface, auto_status, threshold_version ORDER BY surface, auto_status, threshold_version""", p, (rs, i) -> rate(rs)));
        out.put("byCategory", jdbc.query("""
                SELECT c AS surface, auto_status, NULL::int AS threshold_version, count(*) AS flagged,
                       count(*) FILTER (WHERE human_action IS NOT NULL) AS reviewed,
                       count(*) FILTER (WHERE overturned) AS overturned, count(*) FILTER (WHERE confirmed) AS confirmed
                FROM moderation_decision_outcomes, unnest(categories) AS c
                WHERE auto_status IN ('REVIEW','REJECTED') AND auto_at > now() - make_interval(days => :d)
                GROUP BY c, auto_status ORDER BY c, auto_status""", p, (rs, i) -> {
            Map<String, Object> m = rate(rs);
            m.put("category", m.remove("surface"));
            m.remove("thresholdVersion");
            return m;
        }));
        out.put("byModelVersion", jdbc.query("""
                SELECT model_version AS surface, auto_status, NULL::int AS threshold_version, count(*) AS flagged,
                       count(*) FILTER (WHERE human_action IS NOT NULL) AS reviewed,
                       count(*) FILTER (WHERE overturned) AS overturned, count(*) FILTER (WHERE confirmed) AS confirmed
                FROM moderation_decision_outcomes
                WHERE auto_status IN ('REVIEW','REJECTED') AND auto_at > now() - make_interval(days => :d)
                GROUP BY model_version, auto_status ORDER BY model_version, auto_status""", p, (rs, i) -> {
            Map<String, Object> m = rate(rs);
            m.put("modelVersion", m.remove("surface"));
            m.remove("thresholdVersion");
            return m;
        }));
        out.put("appeals", jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE appeal_status <> 'NONE') AS opened,
                       count(*) FILTER (WHERE appeal_status = 'OVERTURNED') AS overturned,
                       count(*) FILTER (WHERE appeal_status = 'UPHELD') AS upheld,
                       count(*) FILTER (WHERE appeal_status = 'OPEN') AS open
                FROM media_moderation WHERE workflow AND appeal_at > now() - make_interval(days => :d)""", p));
        out.put("reviewQueue", jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE workflow_status = 'REVIEW') AS inReview,
                       count(*) FILTER (WHERE workflow_status = 'SCAN_FAILED') AS scanFailed,
                       count(*) FILTER (WHERE workflow_status IN ('PENDING_SCAN','SCANNING')) AS inFlight,
                       COALESCE(EXTRACT(EPOCH FROM (now() - min(updated_at) FILTER (WHERE workflow_status = 'REVIEW')))/60, 0)::bigint AS oldestReviewMinutes
                FROM media_moderation WHERE workflow""", Map.of()));
        out.put("timeToDecisionSeconds", jdbc.queryForMap("""
                SELECT COALESCE(percentile_cont(0.5) WITHIN GROUP (ORDER BY secs), 0)::int AS p50,
                       COALESCE(percentile_cont(0.95) WITHIN GROUP (ORDER BY secs), 0)::int AS p95, count(*) AS n
                FROM (SELECT EXTRACT(EPOCH FROM (decided_at - created_at)) AS secs FROM media_moderation
                      WHERE workflow AND decided_at IS NOT NULL AND decided_by = 'system'
                        AND created_at > now() - make_interval(days => :d)) t""", p));
        out.put("humanTimeToDecisionSeconds", jdbc.queryForMap("""
                SELECT COALESCE(percentile_cont(0.5) WITHIN GROUP (ORDER BY secs), 0)::int AS p50,
                       COALESCE(percentile_cont(0.95) WITHIN GROUP (ORDER BY secs), 0)::int AS p95, count(*) AS n
                FROM (SELECT EXTRACT(EPOCH FROM (h.at - a.auto_at)) AS secs FROM moderation_decision_outcomes a
                      JOIN LATERAL (SELECT at FROM moderation_actions x WHERE x.asset_id = a.asset_id AND x.action IN ('MANUAL_APPROVE','MANUAL_REJECT')
                                    ORDER BY x.id DESC LIMIT 1) h ON true
                      WHERE a.auto_status = 'REVIEW' AND a.auto_at > now() - make_interval(days => :d)) t""", p));
        out.put("note", "Measured only over items a person reviewed. Items the system approved are not in these rates, so false NEGATIVES are not measured here. "
                + "Rates are noise until there is real traffic and a calibration set.");
        return out;
    }

    private static Map<String, Object> rate(ResultSet rs) throws SQLException {
        long flagged = rs.getLong("flagged"), reviewed = rs.getLong("reviewed"), overturned = rs.getLong("overturned"), confirmed = rs.getLong("confirmed");
        Map<String, Object> m = new HashMap<>();
        m.put("surface", rs.getString("surface"));
        m.put("autoStatus", rs.getString("auto_status"));
        m.put("thresholdVersion", rs.getObject("threshold_version"));
        m.put("flagged", flagged);
        m.put("reviewed", reviewed);
        m.put("overturned", overturned);
        m.put("confirmed", confirmed);
        m.put("overturnRate", reviewed == 0 ? null : (double) overturned / reviewed);
        m.put("precisionAmongReviewed", reviewed == 0 ? null : (double) confirmed / reviewed);
        return m;
    }

    private static String cut(String s, int n) { return s == null ? null : s.length() <= n ? s : s.substring(0, n); }
}
