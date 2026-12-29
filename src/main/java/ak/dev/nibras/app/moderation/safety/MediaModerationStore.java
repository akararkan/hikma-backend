package ak.dev.nibras.app.moderation.safety;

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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Plain JDBC access to {@code media_moderation} and {@code moderation_model_results} (migration 012). Scores and decisions only — never media. */
@Repository
public class MediaModerationStore {

    public static final String PENDING = "PENDING", APPROVED = "APPROVED", HELD = "HELD", REJECTED = "REJECTED";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public MediaModerationStore(NamedParameterJdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public record Row(UUID assetId, UUID ownerId, String surface, String kind, String mode, boolean enforcing,
                      boolean holdRequired, boolean reported, String state, Double firstModelScore, String executionPlan,
                      Integer fusionVersion, String fusionResult, Boolean modelsAgree, List<String> categories,
                      String coverage, List<String> reviewLabels, UUID caseId, int attempts, String lastError,
                      int revision, OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime scannedAt,
                      OffsetDateTime decidedAt, String decidedBy) {}

    public record ResultRow(String modelName, String modelVersion, String policyHash, Category category, double score,
                            Long frameTMs, String contentSha256, String preprocessing, Integer durationMs) {}

    public record BlockInfo(String state, boolean enforcing, boolean holdRequired) {}

    private final RowMapper<Row> rowMapper = (rs, i) -> new Row(
            rs.getObject("asset_id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getString("surface"),
            rs.getString("kind"), rs.getString("mode"), rs.getBoolean("enforcing"), rs.getBoolean("hold_required"),
            rs.getBoolean("reported"), rs.getString("state"), dbl(rs, "first_model_score"),
            rs.getString("execution_plan"), (Integer) rs.getObject("fusion_version", Integer.class),
            rs.getString("fusion_result"), (Boolean) rs.getObject("models_agree", Boolean.class),
            textArray(rs, "categories"), rs.getString("coverage"), textArray(rs, "review_labels"),
            rs.getObject("case_id", UUID.class), rs.getInt("attempts"), rs.getString("last_error"), rs.getInt("revision"),
            rs.getObject("created_at", OffsetDateTime.class), rs.getObject("updated_at", OffsetDateTime.class),
            rs.getObject("scanned_at", OffsetDateTime.class), rs.getObject("decided_at", OffsetDateTime.class),
            rs.getString("decided_by"));

    private static Double dbl(ResultSet rs, String col) throws SQLException {
        java.math.BigDecimal v = rs.getBigDecimal(col);
        return v == null ? null : v.doubleValue();
    }

    private static List<String> textArray(ResultSet rs, String col) throws SQLException {
        java.sql.Array a = rs.getArray(col);
        if (a == null) return List.of();
        Object[] v = (Object[]) a.getArray();
        List<String> out = new ArrayList<>(v.length);
        for (Object o : v) out.add(String.valueOf(o));
        return out;
    }

    static String pgArray(List<String> values) {
        if (values == null) return null;
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append('}').toString();
    }

    private String json(Object o) {
        if (o == null) return null;
        try { return mapper.writeValueAsString(o); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    // ── enrollment / state ───────────────────────────────────────────────

    /** @return true when a new row was created (idempotent: a re-enrollment keeps the existing row). */
    public boolean insertIfAbsent(UUID assetId, UUID ownerId, String surface, String kind, SafetyMode mode,
                                  boolean enforcing, boolean holdRequired, boolean reported, Double firstScore,
                                  ExecutionPlan plan) {
        return jdbc.update("""
                INSERT INTO media_moderation (asset_id, owner_id, surface, kind, mode, enforcing, hold_required, reported,
                                              state, first_model_score, execution_plan)
                VALUES (:id, :owner, :surface, :kind, :mode, :enf, :hold, :rep, 'PENDING', :first, CAST(:plan AS jsonb))
                ON CONFLICT (asset_id) DO NOTHING""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("owner", ownerId).addValue("surface", surface)
                        .addValue("kind", kind).addValue("mode", mode.name()).addValue("enf", enforcing)
                        .addValue("hold", holdRequired).addValue("rep", reported).addValue("first", firstScore)
                        .addValue("plan", plan == null ? null : json(plan.toMap()))) > 0;
    }

    public Optional<Row> find(UUID assetId) {
        List<Row> r = jdbc.query("SELECT * FROM media_moderation WHERE asset_id = :id", Map.of("id", assetId), rowMapper);
        return r.stream().findFirst();
    }

    /** Cheap lookup for the media proxy hot path. */
    public Optional<BlockInfo> blockInfo(UUID assetId) {
        return jdbc.query("SELECT state, enforcing, hold_required FROM media_moderation WHERE asset_id = :id",
                Map.of("id", assetId), (rs, i) -> new BlockInfo(rs.getString(1), rs.getBoolean(2), rs.getBoolean(3))).stream().findFirst();
    }

    /** Bulk proxy-style lookup: one query for a page of assets. */
    public Map<UUID, BlockInfo> blockInfos(java.util.Collection<UUID> assetIds) {
        Map<UUID, BlockInfo> out = new HashMap<>();
        if (assetIds == null || assetIds.isEmpty()) return out;
        jdbc.query("SELECT asset_id, state, enforcing, hold_required FROM media_moderation WHERE asset_id IN (:ids)",
                Map.of("ids", assetIds), (rs, i) -> {
                    out.put(rs.getObject(1, UUID.class), new BlockInfo(rs.getString(2), rs.getBoolean(3), rs.getBoolean(4)));
                    return null;
                });
        return out;
    }

    public void setPlan(UUID assetId, ExecutionPlan plan, Double firstScore) {
        jdbc.update("""
                UPDATE media_moderation SET execution_plan = CAST(:plan AS jsonb),
                       first_model_score = COALESCE(:first, first_model_score), updated_at = now() WHERE asset_id = :id""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("plan", json(plan.toMap())).addValue("first", firstScore));
    }

    public void markScanned(UUID assetId, String state, FusionDecision d, Map<String, Object> coverage, UUID caseId, String by, boolean enforcing) {
        jdbc.update("""
                UPDATE media_moderation SET state = :state, fusion_version = :fv, fusion_result = CAST(:fr AS jsonb),
                       models_agree = :agree, categories = CAST(:cats AS text[]), coverage = CAST(:cov AS jsonb),
                       case_id = COALESCE(:case, case_id), scanned_at = now(), updated_at = now(),
                       enforcing = :enf, hold_required = false, revision = revision + 1,
                       decided_at = CASE WHEN :state IN ('APPROVED','REJECTED') THEN now() ELSE decided_at END,
                       decided_by = CASE WHEN :state IN ('APPROVED','REJECTED') THEN :by ELSE decided_by END,
                       last_error = NULL
                WHERE asset_id = :id""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("state", state).addValue("fv", d.fusionVersion())
                        .addValue("fr", json(d.toMap())).addValue("agree", d.modelsAgree())
                        .addValue("cats", pgArray(d.triggered().stream().map(Enum::name).toList()))
                        .addValue("cov", json(coverage)).addValue("case", caseId).addValue("by", by).addValue("enf", enforcing));
    }

    public boolean setState(UUID assetId, String state, String by) {
        return jdbc.update("""
                UPDATE media_moderation SET state = :state, updated_at = now(), decided_at = now(), decided_by = :by,
                       revision = revision + 1 WHERE asset_id = :id AND state <> :state""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("state", state).addValue("by", by)) > 0;
    }

    public void markReported(UUID assetId) {
        jdbc.update("UPDATE media_moderation SET reported = true, updated_at = now() WHERE asset_id = :id", Map.of("id", assetId));
    }

    public void bumpAttempts(UUID assetId, String error) {
        jdbc.update("UPDATE media_moderation SET attempts = attempts + 1, last_error = :e, updated_at = now() WHERE asset_id = :id",
                Map.of("id", assetId, "e", error == null ? "" : error.substring(0, Math.min(500, error.length()))));
    }

    /** Optimistic-locked label edit (spec §9). @return false when {@code revision} no longer matches. */
    public boolean updateLabels(UUID assetId, int revision, List<String> labels) {
        return jdbc.update("""
                UPDATE media_moderation SET review_labels = CAST(:l AS text[]), revision = revision + 1, updated_at = now()
                WHERE asset_id = :id AND revision = :rev""",
                new MapSqlParameterSource().addValue("id", assetId).addValue("rev", revision).addValue("l", pgArray(labels))) > 0;
    }

    // ── scores ───────────────────────────────────────────────────────────

    public void replaceResults(UUID assetId, String modelName, List<ResultRow> rows) {
        jdbc.update("DELETE FROM moderation_model_results WHERE asset_id = :id AND model_name = :m", Map.of("id", assetId, "m", modelName));
        for (ResultRow r : rows) {
            jdbc.update("""
                    INSERT INTO moderation_model_results (asset_id, model_name, model_version, policy_hash, category, score,
                                                          frame_t_ms, content_sha256, preprocessing, duration_ms)
                    VALUES (:id, :m, :v, :p, :c, :s, :t, :sha, :pre, :d)""",
                    new MapSqlParameterSource().addValue("id", assetId).addValue("m", r.modelName()).addValue("v", r.modelVersion())
                            .addValue("p", r.policyHash()).addValue("c", r.category().name()).addValue("s", r.score())
                            .addValue("t", r.frameTMs()).addValue("sha", r.contentSha256()).addValue("pre", r.preprocessing())
                            .addValue("d", r.durationMs()));
        }
    }

    public List<ResultRow> results(UUID assetId) {
        return jdbc.query("SELECT * FROM moderation_model_results WHERE asset_id = :id ORDER BY model_name, frame_t_ms NULLS FIRST, category",
                Map.of("id", assetId), (rs, i) -> new ResultRow(rs.getString("model_name"), rs.getString("model_version"),
                        rs.getString("policy_hash"), Category.valueOf(rs.getString("category")), rs.getDouble("score"),
                        (Long) rs.getObject("frame_t_ms", Long.class), rs.getString("content_sha256"),
                        rs.getString("preprocessing"), (Integer) rs.getObject("duration_ms", Integer.class)));
    }

    /** Result cache (spec §10): same bytes + same model revision + same policy text ⇒ same scores. */
    public Optional<Map<Category, Double>> cachedScores(String sha256, String modelName, String modelVersion, String policyHash, int ttlHours) {
        if (sha256 == null || modelVersion == null || policyHash == null) return Optional.empty();
        List<Object[]> rows = jdbc.query("""
                SELECT category, score FROM moderation_model_results
                WHERE content_sha256 = :sha AND model_name = :m AND model_version = :v AND policy_hash = :p
                  AND frame_t_ms IS NULL AND created_at > now() - make_interval(hours => :ttl)
                ORDER BY created_at DESC LIMIT 12""",
                new MapSqlParameterSource().addValue("sha", sha256).addValue("m", modelName).addValue("v", modelVersion)
                        .addValue("p", policyHash).addValue("ttl", ttlHours),
                (rs, i) -> new Object[]{rs.getString(1), rs.getDouble(2)});
        Map<Category, Double> out = new EnumMap<>(Category.class);
        for (Object[] r : rows) out.putIfAbsent(Category.valueOf((String) r[0]), (Double) r[1]);
        return out.size() == Category.values().length ? Optional.of(out) : Optional.empty();
    }

    // ── admin / ops ──────────────────────────────────────────────────────

    public List<Row> list(String state, String surface, String category, Boolean modelsAgree, String modelVersion,
                          int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT m.* FROM media_moderation m WHERE 1=1");
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("limit", limit).addValue("offset", offset);
        if (state != null) { sql.append(" AND m.state = :state"); p.addValue("state", state); }
        if (surface != null) { sql.append(" AND m.surface = :surface"); p.addValue("surface", surface); }
        if (category != null) { sql.append(" AND :cat = ANY(m.categories)"); p.addValue("cat", category); }
        if (modelsAgree != null) { sql.append(" AND m.models_agree = :agree"); p.addValue("agree", modelsAgree); }
        if (modelVersion != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM moderation_model_results r WHERE r.asset_id = m.asset_id AND r.model_version = :mv)");
            p.addValue("mv", modelVersion);
        }
        sql.append(" ORDER BY m.updated_at DESC LIMIT :limit OFFSET :offset");
        return jdbc.query(sql.toString(), p, rowMapper);
    }

    /** PENDING rows with no progress for {@code minutes} — the sweeper re-publishes them. */
    public List<Row> stuckPending(int minutes, int limit) {
        return jdbc.query("""
                SELECT * FROM media_moderation WHERE state = 'PENDING' AND scanned_at IS NULL
                  AND updated_at < now() - make_interval(mins => :m) ORDER BY updated_at LIMIT :l""",
                Map.of("m", minutes, "l", limit), rowMapper);
    }

    public void touch(UUID assetId) {
        jdbc.update("UPDATE media_moderation SET updated_at = now() WHERE asset_id = :id", Map.of("id", assetId));
    }

    public int deleteOlderThan(int days) {
        int a = jdbc.update("DELETE FROM moderation_model_results WHERE created_at < now() - make_interval(days => :d)", Map.of("d", days));
        int b = jdbc.update("DELETE FROM media_moderation WHERE state <> 'PENDING' AND updated_at < now() - make_interval(days => :d)", Map.of("d", days));
        return a + b;
    }

    public Map<String, Object> stats(int days) {
        Map<String, Object> out = new HashMap<>();
        MapSqlParameterSource p = new MapSqlParameterSource("d", days);
        out.put("byState", jdbc.query("SELECT state, count(*) FROM media_moderation WHERE created_at > now() - make_interval(days => :d) GROUP BY state",
                p, (rs, i) -> Map.entry(rs.getString(1), rs.getLong(2))).stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
        Map<String, Object> agree = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE models_agree IS NOT NULL) AS compared,
                       count(*) FILTER (WHERE models_agree = true) AS agreed,
                       count(*) FILTER (WHERE models_agree = false) AS disagreed
                FROM media_moderation WHERE created_at > now() - make_interval(days => :d)""", p);
        long compared = ((Number) agree.get("compared")).longValue();
        out.put("compared", compared);
        out.put("agreed", agree.get("agreed"));
        out.put("disagreed", agree.get("disagreed"));
        out.put("agreementRate", compared == 0 ? null : ((Number) agree.get("agreed")).doubleValue() / compared);
        out.put("clearedUncertainBySg2", jdbc.queryForObject("""
                SELECT count(*) FROM media_moderation WHERE created_at > now() - make_interval(days => :d)
                  AND fusion_result->>'ruleFired' = 'S4_UNCERTAIN_LOW_CLEARED'""", p, Long.class));
        out.put("oldestPendingMinutes", jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (now() - min(created_at)))/60, 0)::bigint FROM media_moderation WHERE state = 'PENDING'""",
                Map.of(), Long.class));
        out.put("latencyMs", jdbc.queryForMap("""
                SELECT COALESCE(percentile_cont(0.5) WITHIN GROUP (ORDER BY duration_ms), 0)::int AS p50,
                       COALESCE(percentile_cont(0.95) WITHIN GROUP (ORDER BY duration_ms), 0)::int AS p95
                FROM moderation_model_results WHERE model_name = 'shieldgemma-2-4b-it' AND duration_ms IS NOT NULL
                  AND created_at > now() - make_interval(days => :d)""", p));
        // Reviewer overturn: how often the human label contradicts the automatic outcome (per category).
        out.put("reviewLabels", jdbc.query("""
                SELECT split_part(l, ':', 1) AS category, split_part(l, ':', 2) AS verdict, count(*)
                FROM media_moderation, unnest(review_labels) AS l
                WHERE created_at > now() - make_interval(days => :d) GROUP BY 1, 2 ORDER BY 1, 2""",
                p, (rs, i) -> Map.of("category", rs.getString(1), "verdict", rs.getString(2), "count", rs.getLong(3))));
        return out;
    }
}
