package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Analysis;
import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static ak.dev.nibras.app.common.jdbc.Sql.names;

/**
 * PostgreSQL access for {@code media_images}, {@code media_image_variants} and {@code media_image_jobs}.
 * Every state change is an atomic compare-and-set, so concurrent workers, a replayed message or the
 * sweeper can never move an image through an illegal transition or process one job twice (spec §9.5).
 */
@Component
public class ImageStore {

    private final NamedParameterJdbcTemplate jdbc;

    public ImageStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record ImageRow(UUID id, UUID ownerId, String surface, String source, String originalKey, String originalSha256,
                           Long originalSize, String originalFormat, String originalMime, Integer width, Integer height,
                           Boolean hasRealAlpha, boolean animated, String contentClass, String placeholderType,
                           String placeholderHash, String dominantColor, Long phash, Integer tierCap, Status status,
                           int processingVersion, String configHash, String errorCode, String errorMessage, int attempts,
                           OffsetDateTime createdAt, OffsetDateTime processedAt) { }

    public record StoredVariant(UUID id, String variant, String format, String mime, int width, int height, long sizeBytes,
                                Integer quality, boolean lossless, Integer effort, String metric, Double score,
                                boolean noGain, UUID aliasOfId, String aliasOf, String storageKey, int processingVersion) { }

    // ── images ───────────────────────────────────────────────────────────────

    /** Idempotent: a second create for the same id leaves the first row untouched. @return true when inserted. */
    public boolean create(UUID id, UUID ownerId, String surface, String source, String originalKey, String sha256,
                          Long size, String mime, Integer tierCap, int version, String configHash, Status status) {
        return jdbc.update("""
                INSERT INTO media_images (id, owner_id, surface, source, original_key, original_sha256, original_size_bytes,
                    original_mime, tier_cap, status, processing_version, config_hash)
                VALUES (:id, :owner, :surface, :source, :key, :sha, :size, :mime, :tier, :status, :ver, :cfg)
                ON CONFLICT DO NOTHING
                """, new MapSqlParameterSource("id", id).addValue("owner", ownerId).addValue("surface", surface)
                .addValue("source", source).addValue("key", originalKey).addValue("sha", sha256).addValue("size", size)
                .addValue("mime", mime).addValue("tier", tierCap).addValue("status", status.name())
                .addValue("ver", version).addValue("cfg", configHash)) > 0;
    }

    public Optional<ImageRow> find(UUID id) {
        List<ImageRow> l = jdbc.query("SELECT * FROM media_images WHERE id = :id",
                new MapSqlParameterSource("id", id), (rs, i) -> map(rs));
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    /**
     * Compare-and-set. {@code allowedFrom} = the statuses the row may currently have; returns whether this call
     * moved it. {@code attemptsDelta} lets the sweeper count a retry in the same statement.
     */
    public boolean cas(UUID id, Collection<Status> allowedFrom, Status to, String errorCode, String errorMessage, int attemptsDelta) {
        return jdbc.update("""
                UPDATE media_images SET status = :to, error_code = :ec, error_message = :em,
                       attempts = attempts + :ad, updated_at = now(),
                       processed_at = CASE WHEN :to IN ('READY','REJECTED','FAILED') THEN now() ELSE processed_at END
                 WHERE id = :id AND status = ANY(:from)
                """, new MapSqlParameterSource("id", id).addValue("to", to.name())
                .addValue("from", names(allowedFrom)).addValue("ec", errorCode)
                .addValue("em", trim(errorMessage, 300)).addValue("ad", attemptsDelta)) > 0;
    }

    /** New processing version for an existing image: back to UPLOADED so the state machine runs again. */
    public void bumpVersion(UUID id, int version, String configHash) {
        jdbc.update("""
                UPDATE media_images SET processing_version = :v, config_hash = :c, status = 'UPLOADED', error_code = NULL,
                       error_message = NULL, attempts = 0, updated_at = now() WHERE id = :id AND status <> 'REJECTED'
                """, new MapSqlParameterSource("id", id).addValue("v", version).addValue("c", configHash));
    }

    public void setAnalysis(UUID id, Analysis a) {
        if (a == null) return;
        jdbc.update("""
                UPDATE media_images SET original_format = COALESCE(:fmt, original_format), original_mime = COALESCE(:mime, original_mime),
                       original_width = COALESCE(:w, original_width), original_height = COALESCE(:h, original_height),
                       has_real_alpha = COALESCE(:alpha, has_real_alpha), is_animated = COALESCE(:anim, is_animated),
                       content_class = COALESCE(:cc, content_class), placeholder_type = COALESCE(:pt, placeholder_type),
                       placeholder_hash = COALESCE(:ph, placeholder_hash), dominant_color = COALESCE(:dc, dominant_color),
                       phash = COALESCE(:phash, phash),
                       original_sha256 = COALESCE(original_sha256, :sha),
                       original_size_bytes = COALESCE(original_size_bytes, :size),
                       updated_at = now()
                 WHERE id = :id
                """, new MapSqlParameterSource("id", id).addValue("fmt", a.format()).addValue("mime", a.mime())
                .addValue("w", a.width()).addValue("h", a.height()).addValue("alpha", a.hasRealAlpha())
                .addValue("anim", a.animated()).addValue("cc", a.contentClass())
                .addValue("pt", a.placeholder() == null ? null : a.placeholder().type())
                .addValue("ph", a.placeholder() == null ? null : a.placeholder().value())
                .addValue("dc", a.placeholder() == null ? null : a.placeholder().dominantColor())
                .addValue("phash", a.phash()).addValue("sha", a.sha256()).addValue("size", a.sizeBytes()));
    }

    public List<ImageRow> stuck(int olderThanMinutes, int limit) {
        return jdbc.query("""
                SELECT * FROM media_images WHERE status IN ('UPLOADED','VALIDATING','PROCESSING','PARTIAL')
                   AND updated_at < now() - make_interval(mins => :m) ORDER BY updated_at LIMIT :lim
                """, new MapSqlParameterSource("m", olderThanMinutes).addValue("lim", limit), (rs, i) -> map(rs));
    }

    /** Paint-before-bytes data for a page of images (ThumbHash + dominant colour); only images whose worker produced one. */
    public Map<UUID, ImageModel.Placeholder> placeholders(Collection<UUID> ids) {
        Map<UUID, ImageModel.Placeholder> out = new HashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        jdbc.query("""
                SELECT id, placeholder_type, placeholder_hash, dominant_color FROM media_images
                 WHERE id IN (:ids) AND placeholder_hash IS NOT NULL
                """, new MapSqlParameterSource("ids", ids), rs -> {
            out.put(uuid(rs, "id"), new ImageModel.Placeholder(rs.getString("placeholder_type"), rs.getString("placeholder_hash"), rs.getString("dominant_color")));
        });
        return out;
    }

    /** BF3: a page of images in one query (chat media enrichment). */
    public List<ImageRow> findAll(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return jdbc.query("SELECT * FROM media_images WHERE id IN (:ids)", new MapSqlParameterSource("ids", ids), (rs, i) -> map(rs));
    }

    /** BF3: the variants of each image's CURRENT processing version, in one query. */
    public Map<UUID, List<StoredVariant>> currentVariants(Collection<UUID> ids) {
        Map<UUID, List<StoredVariant>> out = new HashMap<>();
        if (ids == null || ids.isEmpty()) return out;
        jdbc.query("""
                SELECT v.* FROM media_image_variants v
                  JOIN media_images i ON i.id = v.image_id AND i.processing_version = v.processing_version
                 WHERE i.id IN (:ids) ORDER BY v.variant, v.format
                """, new MapSqlParameterSource("ids", ids), rs -> {
            StoredVariant sv = variantOf(rs);
            out.computeIfAbsent(uuid(rs, "image_id"), k -> new ArrayList<>()).add(sv);
        });
        return out;
    }

    public Map<String, Long> countByStatus() {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) n FROM media_images GROUP BY 1 ORDER BY 1", rs -> { out.put(rs.getString("status"), rs.getLong("n")); });
        return out;
    }

    // ── variants ─────────────────────────────────────────────────────────────

    /**
     * Upsert a result's variants. Aliases are written after the real files so they can point at them. A repeated
     * message rewrites identical rows (natural key), which is what makes result handling idempotent.
     */
    @Transactional
    public void upsertVariants(UUID imageId, int version, Lane lane, List<VariantResult> variants) {
        if (variants == null || variants.isEmpty()) return;
        List<VariantResult> real = variants.stream().filter(v -> v.aliasOf() == null).toList();
        List<VariantResult> aliases = variants.stream().filter(v -> v.aliasOf() != null).toList();
        for (VariantResult v : real) insertVariant(imageId, version, lane, v, null);
        for (VariantResult v : aliases) {
            UUID target = idOf(imageId, version, v.aliasOf().variant(), v.aliasOf().format());
            insertVariant(imageId, version, lane, v, target);
        }
    }

    private void insertVariant(UUID imageId, int version, Lane lane, VariantResult v, UUID aliasId) {
        jdbc.update("""
                INSERT INTO media_image_variants (id, image_id, processing_version, variant, format, mime_type, width, height,
                    size_bytes, quality, lossless, encoder_effort, quality_metric, quality_score, no_gain,
                    alias_of_variant_id, alias_of, storage_key, lane, encode_ms)
                VALUES (:id, :img, :ver, :variant, :format, :mime, :w, :h, :size, :q, :lossless, :effort, :metric, :score,
                    :nogain, :alias, :aliasName, :key, :lane, :ms)
                ON CONFLICT (image_id, processing_version, variant, format) DO UPDATE SET
                    mime_type = EXCLUDED.mime_type, width = EXCLUDED.width, height = EXCLUDED.height,
                    size_bytes = EXCLUDED.size_bytes, quality = EXCLUDED.quality, lossless = EXCLUDED.lossless,
                    encoder_effort = EXCLUDED.encoder_effort, quality_metric = EXCLUDED.quality_metric,
                    quality_score = EXCLUDED.quality_score, no_gain = EXCLUDED.no_gain,
                    alias_of_variant_id = EXCLUDED.alias_of_variant_id, alias_of = EXCLUDED.alias_of,
                    storage_key = EXCLUDED.storage_key, lane = EXCLUDED.lane, encode_ms = EXCLUDED.encode_ms
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("img", imageId).addValue("ver", version)
                .addValue("variant", v.variant().toUpperCase()).addValue("format", v.format().toLowerCase())
                .addValue("mime", v.mime()).addValue("w", v.width()).addValue("h", v.height())
                .addValue("size", v.sizeBytes()).addValue("q", v.quality()).addValue("lossless", v.lossless())
                .addValue("effort", v.effort()).addValue("metric", v.metric()).addValue("score", v.score())
                .addValue("nogain", v.noGain()).addValue("alias", aliasId)
                .addValue("aliasName", v.aliasOf() == null ? null : v.aliasOf().variant().toUpperCase() + "/" + v.aliasOf().format().toLowerCase())
                .addValue("key", v.storageKey()).addValue("lane", lane == null ? null : lane.name()).addValue("ms", v.encodeMs()));
    }

    private UUID idOf(UUID imageId, int version, String variant, String format) {
        List<UUID> l = jdbc.queryForList("""
                SELECT id FROM media_image_variants WHERE image_id = :img AND processing_version = :ver
                   AND variant = :v AND format = :f
                """, new MapSqlParameterSource("img", imageId).addValue("ver", version)
                .addValue("v", variant.toUpperCase()).addValue("f", format.toLowerCase()), UUID.class);
        return l.isEmpty() ? null : l.get(0);
    }

    public List<StoredVariant> variants(UUID imageId, int version) {
        return jdbc.query("""
                SELECT * FROM media_image_variants WHERE image_id = :img AND processing_version = :ver
                 ORDER BY variant, format
                """, new MapSqlParameterSource("img", imageId).addValue("ver", version), (rs, i) -> variantOf(rs));
    }

    private static StoredVariant variantOf(ResultSet rs) throws SQLException {
        return new StoredVariant(
                uuid(rs, "id"), rs.getString("variant"), rs.getString("format"), rs.getString("mime_type"),
                rs.getInt("width"), rs.getInt("height"), rs.getLong("size_bytes"), integer(rs, "quality"),
                rs.getBoolean("lossless"), integer(rs, "encoder_effort"), rs.getString("quality_metric"),
                rs.getObject("quality_score") == null ? null : rs.getDouble("quality_score"), rs.getBoolean("no_gain"),
                uuid(rs, "alias_of_variant_id"), rs.getString("alias_of"), rs.getString("storage_key"),
                rs.getInt("processing_version"));
    }

    /** Every storage key (all versions) an image owns — used by deletion. */
    public List<String> allKeys(UUID imageId) {
        List<String> keys = new ArrayList<>(jdbc.queryForList("""
                SELECT DISTINCT storage_key FROM media_image_variants WHERE image_id = :id AND alias_of_variant_id IS NULL
                """, new MapSqlParameterSource("id", imageId), String.class));
        jdbc.queryForList("SELECT original_key FROM media_images WHERE id = :id",
                new MapSqlParameterSource("id", imageId), String.class).forEach(keys::add);
        return keys;
    }

    // ── jobs (atomic claim) ──────────────────────────────────────────────────

    public void ensureJob(UUID imageId, Lane lane, int version, String configHash) {
        jdbc.update("""
                INSERT INTO media_image_jobs (image_id, lane, processing_version, config_hash)
                VALUES (:id, :lane, :ver, :cfg) ON CONFLICT DO NOTHING
                """, jobKey(imageId, lane, version, configHash));
    }

    /**
     * The exactly-once gate. Wins only when the job is QUEUED, or CLAIMED by a worker whose claim has outlived
     * {@code timeoutSeconds} (it crashed). DONE / REJECTED jobs are never re-claimed.
     */
    public boolean claim(UUID imageId, Lane lane, int version, String configHash, String workerId, int timeoutSeconds) {
        return jdbc.update("""
                UPDATE media_image_jobs SET state = 'CLAIMED', claimed_by = :w, claimed_at = now(), attempts = attempts + 1
                 WHERE image_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg
                   AND (state = 'QUEUED' OR (state = 'CLAIMED' AND claimed_at < now() - make_interval(secs => :t)))
                """, jobKey(imageId, lane, version, configHash).addValue("w", workerId).addValue("t", timeoutSeconds)) > 0;
    }

    public void finishJob(UUID imageId, Lane lane, int version, String configHash, String state, String error) {
        jdbc.update("""
                UPDATE media_image_jobs SET state = :s, finished_at = now(), last_error = :e
                 WHERE image_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg
                """, jobKey(imageId, lane, version, configHash).addValue("s", state).addValue("e", trim(error, 300)));
    }

    /** A retry puts the job back to QUEUED so the next delivery can claim it. */
    public void requeueJob(UUID imageId, Lane lane, int version, String configHash, String error) {
        finishJob(imageId, lane, version, configHash, "QUEUED", error);
        jdbc.update("""
                UPDATE media_image_jobs SET finished_at = NULL, claimed_at = NULL, claimed_by = NULL
                 WHERE image_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg
                """, jobKey(imageId, lane, version, configHash));
    }

    public Optional<String> jobState(UUID imageId, Lane lane, int version, String configHash) {
        List<String> l = jdbc.queryForList("""
                SELECT state FROM media_image_jobs WHERE image_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg
                """, jobKey(imageId, lane, version, configHash), String.class);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    private static MapSqlParameterSource jobKey(UUID id, Lane lane, int ver, String cfg) {
        return new MapSqlParameterSource("id", id).addValue("lane", lane.name()).addValue("ver", ver).addValue("cfg", cfg);
    }

    // ── mapping ──────────────────────────────────────────────────────────────

    private static ImageRow map(ResultSet rs) throws SQLException {
        return new ImageRow(uuid(rs, "id"), uuid(rs, "owner_id"), rs.getString("surface"), rs.getString("source"),
                rs.getString("original_key"), rs.getString("original_sha256"), longv(rs, "original_size_bytes"),
                rs.getString("original_format"), rs.getString("original_mime"), integer(rs, "original_width"),
                integer(rs, "original_height"), (Boolean) rs.getObject("has_real_alpha"), rs.getBoolean("is_animated"),
                rs.getString("content_class"), rs.getString("placeholder_type"), rs.getString("placeholder_hash"),
                rs.getString("dominant_color"), longv(rs, "phash"), integer(rs, "tier_cap"),
                Status.valueOf(rs.getString("status")), rs.getInt("processing_version"), rs.getString("config_hash"),
                rs.getString("error_code"), rs.getString("error_message"), rs.getInt("attempts"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("processed_at", OffsetDateTime.class));
    }

    private static UUID uuid(ResultSet rs, String c) throws SQLException {
        Object o = rs.getObject(c);
        return o == null ? null : (o instanceof UUID u ? u : UUID.fromString(o.toString()));
    }

    private static Integer integer(ResultSet rs, String c) throws SQLException { int v = rs.getInt(c); return rs.wasNull() ? null : v; }

    private static Long longv(ResultSet rs, String c) throws SQLException { long v = rs.getLong(c); return rs.wasNull() ? null : v; }

    private static String trim(String s, int n) { return s == null ? null : (s.length() <= n ? s : s.substring(0, n)); }

    static OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC); }
}
