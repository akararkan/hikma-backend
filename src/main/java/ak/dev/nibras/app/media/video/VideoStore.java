package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * JDBC access to the three video tables. Direct SQL on purpose — the state machine is enforced by compare-and-set
 * updates ({@link #cas}) and the exactly-once gate is an atomic UPDATE ({@link #claim}); an ORM adds nothing there.
 */
@Repository
public class VideoStore {

    private final NamedParameterJdbcTemplate jdbc;

    public VideoStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    // ── videos ───────────────────────────────────────────────────────────────

    public void create(UUID id, UUID assetId, UUID ownerId, String useCase, String surface, String source, String originalKey,
                       String sha, Long declared, Long actual, String mime, int version, String cfgHash, Status status) {
        jdbc.update("""
                INSERT INTO media_videos (id, asset_id, owner_id, use_case, surface, source, original_key, original_sha256,
                       declared_size_bytes, original_size_bytes, original_mime, status, processing_version, config_hash)
                VALUES (:id, :asset, :owner, :uc, :surface, :source, :key, :sha, :declared, :actual, :mime, :status, :ver, :cfg)
                ON CONFLICT (id) DO NOTHING
                """, new MapSqlParameterSource("id", id).addValue("asset", assetId).addValue("owner", ownerId)
                .addValue("uc", useCase.toUpperCase(Locale.ROOT)).addValue("surface", surface).addValue("source", source)
                .addValue("key", originalKey).addValue("sha", sha).addValue("declared", declared).addValue("actual", actual)
                .addValue("mime", mime).addValue("status", status.name()).addValue("ver", version).addValue("cfg", cfgHash));
    }

    public Optional<VideoRow> find(UUID id) {
        List<VideoRow> l = jdbc.query("SELECT * FROM media_videos WHERE id = :id", new MapSqlParameterSource("id", id), (rs, i) -> map(rs));
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public Optional<VideoRow> findByAsset(UUID assetId) { return find(assetId); }

    /**
     * Batch form of {@link #find}: one statement for a whole page of videos (perf: the reel list used to ask once per
     * reel). Ids without a row are simply absent from the map.
     */
    public Map<UUID, VideoRow> findAll(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        Map<UUID, VideoRow> out = new HashMap<>();
        jdbc.query("SELECT * FROM media_videos WHERE id IN (:ids)", new MapSqlParameterSource("ids", ids),
                (rs, i) -> map(rs)).forEach(r -> out.put(r.id(), r));
        return out;
    }

    /**
     * Batch form of {@link #renditions}: the renditions at EACH video's current processing version, grouped by video,
     * in one statement (same ordering as the single-video query).
     */
    public Map<UUID, List<RenditionRow>> currentRenditions(Collection<UUID> videoIds) {
        if (videoIds == null || videoIds.isEmpty()) return Map.of();
        Map<UUID, List<RenditionRow>> out = new HashMap<>();
        jdbc.query("SELECT r.* FROM media_video_renditions r JOIN media_videos v "
                        + "ON v.id = r.video_id AND v.processing_version = r.processing_version "
                        + "WHERE r.video_id IN (:ids) ORDER BY r.video_id, r.rung DESC, r.codec, r.packaging",
                new MapSqlParameterSource("ids", videoIds), (rs, i) -> renditionRow(rs))
                .forEach(r -> out.computeIfAbsent(r.videoId(), k -> new ArrayList<>()).add(r));
        return out;
    }

    /**
     * Compare-and-set: moves the row only if its current status is one of {@code from} AND the state machine allows
     * the move. Returns whether this call won. {@code attemptsDelta} lets the sweeper count a republish atomically.
     */
    public boolean cas(UUID id, Set<Status> from, Status to, String errorCode, String errorMessage, int attemptsDelta) {
        for (Status f : from) if (!f.canMoveTo(to)) throw new IllegalStateException("illegal transition " + f + " → " + to);
        String in = "'" + String.join("','", from.stream().map(Enum::name).toList()) + "'";
        return jdbc.update("UPDATE media_videos SET status = :to, error_code = :code, error_message = :msg, "
                        + "attempts = attempts + :d, updated_at = now(), "
                        + "processed_at = CASE WHEN :to IN ('READY','FAILED','REJECTED') THEN now() ELSE processed_at END "
                        + "WHERE id = :id AND status IN (" + in + ")",
                new MapSqlParameterSource("id", id).addValue("to", to.name()).addValue("code", errorCode)
                        .addValue("msg", trim(errorMessage, 1000)).addValue("d", attemptsDelta)) > 0;
    }

    public void setProbe(UUID id, ProbeInfo p, String strategy, String planJson, String contentClass) {
        jdbc.update("""
                UPDATE media_videos SET original_container = :fmt, original_vcodec = :vc, original_acodec = :ac, original_bitrate = :br,
                       original_width = :w, original_height = :h, original_fps = :fps, duration_ms = :dur, rotation = :rot,
                       is_hdr = :hdr, has_audio = :aud, strategy = :strat, plan = CAST(:plan AS jsonb), content_class = :cc,
                       updated_at = now()
                 WHERE id = :id
                """, new MapSqlParameterSource("id", id).addValue("fmt", trim(p.formatName(), 60)).addValue("vc", p.vcodec())
                .addValue("ac", p.acodec()).addValue("br", p.effectiveVideoBitrate()).addValue("w", p.orientedWidth())
                .addValue("h", p.orientedHeight()).addValue("fps", p.fps()).addValue("dur", Math.round(p.durationS() * 1000))
                .addValue("rot", p.rotation()).addValue("hdr", p.hdr()).addValue("aud", p.hasAudio()).addValue("strat", strategy)
                .addValue("plan", planJson).addValue("cc", contentClass));
    }

    public void setSha(UUID id, String sha, long size) {
        jdbc.update("UPDATE media_videos SET original_sha256 = :s, original_size_bytes = :z, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("s", sha).addValue("z", size));
    }

    public void setProgress(UUID id, int pct, Integer etaSeconds) {
        jdbc.update("UPDATE media_videos SET progress_pct = :p, eta_seconds = :e, updated_at = now() WHERE id = :id AND progress_pct <= :p",
                new MapSqlParameterSource("id", id).addValue("p", (short) Math.max(0, Math.min(100, pct))).addValue("e", etaSeconds));
    }

    public void markPlayable(UUID id) {
        jdbc.update("UPDATE media_videos SET playable_at = COALESCE(playable_at, now()), updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id));
    }

    public void setPoster(UUID id, String key, UUID posterAssetId) {
        jdbc.update("UPDATE media_videos SET poster_key = :k, poster_asset_id = :a, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("k", key).addValue("a", posterAssetId));
    }

    public void setHlsMaster(UUID id, String key) {
        jdbc.update("UPDATE media_videos SET hls_master_key = :k, updated_at = now() WHERE id = :id", new MapSqlParameterSource("id", id).addValue("k", key));
    }

    public boolean cancelRequested(UUID id) {
        List<Boolean> l = jdbc.queryForList("SELECT cancel_requested FROM media_videos WHERE id = :id", new MapSqlParameterSource("id", id), Boolean.class);
        return l.isEmpty() || Boolean.TRUE.equals(l.get(0));        // a row that vanished is a deleted video: stop
    }

    public void requestCancel(UUID id) {
        jdbc.update("UPDATE media_videos SET cancel_requested = true WHERE id = :id", new MapSqlParameterSource("id", id));
    }

    public void bumpVersion(UUID id, int version, String cfgHash) {
        jdbc.update("UPDATE media_videos SET processing_version = :v, config_hash = :c, status = 'UPLOADED', error_code = NULL, error_message = NULL, "
                        + "progress_pct = 0, attempts = 0, cancel_requested = false, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("v", version).addValue("c", cfgHash));
    }

    public void addView(UUID id) {
        jdbc.update("UPDATE media_videos SET view_count = view_count + 1 WHERE id = :id", new MapSqlParameterSource("id", id));
    }

    /** Bumps the counter and returns the NEW value; empty when {@code id} is not a pipeline video (most media). */
    public OptionalLong addViewReturning(UUID id) {
        List<Long> l = jdbc.queryForList("UPDATE media_videos SET view_count = view_count + 1 WHERE id = :id RETURNING view_count",
                new MapSqlParameterSource("id", id), Long.class);
        return l.isEmpty() ? OptionalLong.empty() : OptionalLong.of(l.get(0));
    }

    /** One video if (and only if) it is promotion-eligible right now: READY, at/above the threshold, no AV1 yet, no promotion job. */
    public Optional<VideoRow> promotionEligible(UUID id, long minViews) {
        return jdbc.query(PROMOTION_SQL.replace("ORDER BY v.view_count DESC LIMIT :l", "AND v.id = :id LIMIT 1"),
                new MapSqlParameterSource("views", minViews).addValue("id", id), (rs, i) -> map(rs)).stream().findFirst();
    }

    /** Rows stuck in a working state for longer than {@code minutes} (lost message, crashed worker, broker restart). */
    public List<VideoRow> stuck(int minutes, int limit) {
        return jdbc.query("""
                SELECT * FROM media_videos
                 WHERE status IN ('UPLOADED','VALIDATING','PLANNING','PROCESSING','PARTIAL')
                   AND updated_at < now() - make_interval(mins => :m)
                 ORDER BY updated_at LIMIT :l
                """, new MapSqlParameterSource("m", minutes).addValue("l", limit), (rs, i) -> map(rs));
    }

    /** Popular, finished videos with no AV1 yet (promotion lane). */
    private static final String PROMOTION_SQL = """
            SELECT v.* FROM media_videos v
             WHERE v.status = 'READY' AND v.view_count >= :views
               AND NOT EXISTS (SELECT 1 FROM media_video_renditions r WHERE r.video_id = v.id
                                AND r.processing_version = v.processing_version AND r.codec = 'av1')
               AND NOT EXISTS (SELECT 1 FROM media_video_jobs j WHERE j.video_id = v.id AND j.lane = 'PROMOTION'
                                AND j.processing_version = v.processing_version)
             ORDER BY v.view_count DESC LIMIT :l
            """;

    public List<VideoRow> promotionCandidates(long minViews, int limit) {
        return jdbc.query(PROMOTION_SQL, new MapSqlParameterSource("views", minViews).addValue("l", limit), (rs, i) -> map(rs));
    }

    /** Cursor page for backfill: videos created after {@code afterCreated} whose version differs from {@code version}. */
    public List<VideoRow> backfillPage(OffsetDateTime afterCreated, int version, String cfgHash, int limit) {
        return jdbc.query("""
                SELECT * FROM media_videos
                 WHERE status IN ('READY','FAILED') AND (processing_version <> :v OR config_hash <> :c)
                   AND (CAST(:after AS timestamptz) IS NULL OR created_at > CAST(:after AS timestamptz))
                 ORDER BY created_at LIMIT :l
                """, new MapSqlParameterSource("v", version).addValue("c", cfgHash)
                .addValue("after", afterCreated == null ? null : java.sql.Timestamp.from(afterCreated.toInstant())).addValue("l", limit),
                (rs, i) -> map(rs));
    }

    // ── renditions ───────────────────────────────────────────────────────────

    public void upsertRendition(RenditionRow r) {
        jdbc.update("""
                INSERT INTO media_video_renditions (id, video_id, processing_version, rung, codec, packaging, width, height, fps,
                       video_bitrate, audio_bitrate, audio_copied, size_bytes, rate_mode, crf, preset, quality_metric, quality_mean,
                       quality_p1, no_gain, quality_fallback, storage_key, encode_ms, size_factor_exceeded)
                VALUES (:id, :vid, :ver, :rung, :codec, :pack, :w, :h, :fps, :vb, :ab, :ac, :size, :mode, :crf, :preset, :metric,
                       :qm, :qp, :ng, :qf, :key, :ms, :sfe)
                ON CONFLICT (video_id, processing_version, rung, codec, packaging) DO UPDATE SET
                       width = EXCLUDED.width, height = EXCLUDED.height, fps = EXCLUDED.fps, video_bitrate = EXCLUDED.video_bitrate,
                       audio_bitrate = EXCLUDED.audio_bitrate, audio_copied = EXCLUDED.audio_copied, size_bytes = EXCLUDED.size_bytes,
                       rate_mode = EXCLUDED.rate_mode, crf = EXCLUDED.crf, preset = EXCLUDED.preset, quality_metric = EXCLUDED.quality_metric,
                       quality_mean = EXCLUDED.quality_mean, quality_p1 = EXCLUDED.quality_p1, no_gain = EXCLUDED.no_gain,
                       quality_fallback = EXCLUDED.quality_fallback, storage_key = EXCLUDED.storage_key, encode_ms = EXCLUDED.encode_ms,
                       size_factor_exceeded = EXCLUDED.size_factor_exceeded
                """, new MapSqlParameterSource("id", UUID.randomUUID()).addValue("vid", r.videoId()).addValue("ver", r.processingVersion())
                .addValue("rung", r.rung()).addValue("codec", r.codec()).addValue("pack", r.packaging()).addValue("w", r.width())
                .addValue("h", r.height()).addValue("fps", r.fps()).addValue("vb", r.videoBitrate()).addValue("ab", r.audioBitrate())
                .addValue("ac", r.audioCopied()).addValue("size", r.sizeBytes()).addValue("mode", r.rateMode()).addValue("crf", r.crf())
                .addValue("preset", r.preset()).addValue("metric", r.qualityMetric()).addValue("qm", r.qualityMean()).addValue("qp", r.qualityP1())
                .addValue("ng", r.noGain()).addValue("qf", r.qualityFallback()).addValue("key", r.storageKey()).addValue("ms", r.encodeMs()).addValue("sfe", r.sizeFactorExceeded()));
    }

    public List<RenditionRow> renditions(UUID videoId, int version) {
        return jdbc.query("SELECT * FROM media_video_renditions WHERE video_id = :id AND processing_version = :v ORDER BY rung DESC, codec, packaging",
                new MapSqlParameterSource("id", videoId).addValue("v", version), (rs, i) -> renditionRow(rs));
    }

    private static RenditionRow renditionRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RenditionRow(
                (UUID) rs.getObject("video_id"), rs.getInt("processing_version"), rs.getInt("rung"), rs.getString("codec"),
                rs.getString("packaging"), rs.getInt("width"), rs.getInt("height"), dbl(rs, "fps"), lng(rs, "video_bitrate"),
                lng(rs, "audio_bitrate"), rs.getBoolean("audio_copied"), rs.getLong("size_bytes"), rs.getString("rate_mode"),
                dbl(rs, "crf"), rs.getString("preset"), rs.getString("quality_metric"), dbl(rs, "quality_mean"), dbl(rs, "quality_p1"),
                rs.getBoolean("no_gain"), rs.getBoolean("quality_fallback"), rs.getString("storage_key"), lng(rs, "encode_ms"),
                rs.getBoolean("size_factor_exceeded"));
    }

    /** Every storage key the video owns (renditions, HLS playlists, poster, original) — used by delete. */
    public List<String> allKeys(UUID videoId) {
        List<String> keys = new ArrayList<>(jdbc.queryForList("SELECT storage_key FROM media_video_renditions WHERE video_id = :id",
                new MapSqlParameterSource("id", videoId), String.class));
        jdbc.query("SELECT original_key, poster_key, hls_master_key FROM media_videos WHERE id = :id", new MapSqlParameterSource("id", videoId), rs -> {
            for (String c : List.of("original_key", "poster_key", "hls_master_key")) { String v = rs.getString(c); if (v != null) keys.add(v); }
        });
        return keys;
    }

    // ── jobs (the exactly-once gate) ─────────────────────────────────────────

    public void ensureJob(UUID id, Lane lane, int version, String cfg) {
        jdbc.update("INSERT INTO media_video_jobs (video_id, lane, processing_version, config_hash) VALUES (:id, :lane, :ver, :cfg) ON CONFLICT DO NOTHING",
                key(id, lane, version, cfg));
    }

    /**
     * Creates the job row and says whether THIS call created it. Two triggers (the view that crosses the threshold, the
     * sweeper) and two instances can race for the same promotion; exactly one wins the insert and publishes.
     */
    public boolean ensureJobFresh(UUID id, Lane lane, int version, String cfg) {
        return jdbc.update("INSERT INTO media_video_jobs (video_id, lane, processing_version, config_hash) VALUES (:id, :lane, :ver, :cfg) ON CONFLICT DO NOTHING",
                key(id, lane, version, cfg)) > 0;
    }

    /** Wins only when QUEUED, or CLAIMED by a worker whose claim has outlived {@code timeoutSeconds} (it crashed). */
    public boolean claim(UUID id, Lane lane, int version, String cfg, String workerId, int timeoutSeconds) {
        return jdbc.update("""
                UPDATE media_video_jobs SET state = 'CLAIMED', claimed_by = :w, claimed_at = now(), attempts = attempts + 1
                 WHERE video_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg
                   AND (state = 'QUEUED' OR (state = 'CLAIMED' AND claimed_at < now() - make_interval(secs => :t)))
                """, key(id, lane, version, cfg).addValue("w", workerId).addValue("t", timeoutSeconds)) > 0;
    }

    public void finishJob(UUID id, Lane lane, int version, String cfg, String state, String error) {
        jdbc.update("UPDATE media_video_jobs SET state = :s, finished_at = now(), last_error = :e "
                        + "WHERE video_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg",
                key(id, lane, version, cfg).addValue("s", state).addValue("e", trim(error, 300)));
    }

    public void requeueJob(UUID id, Lane lane, int version, String cfg, String error) {
        jdbc.update("UPDATE media_video_jobs SET state = 'QUEUED', finished_at = NULL, claimed_at = NULL, claimed_by = NULL, last_error = :e "
                        + "WHERE video_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg",
                key(id, lane, version, cfg).addValue("e", trim(error, 300)));
    }

    public Optional<String> jobState(UUID id, Lane lane, int version, String cfg) {
        List<String> l = jdbc.queryForList("SELECT state FROM media_video_jobs WHERE video_id = :id AND lane = :lane AND processing_version = :ver AND config_hash = :cfg",
                key(id, lane, version, cfg), String.class);
        return l.isEmpty() ? Optional.empty() : Optional.of(l.get(0));
    }

    public boolean allJobsDone(UUID id, int version, String cfg, Collection<Lane> lanes) {
        for (Lane l : lanes) if (!jobState(id, l, version, cfg).map("DONE"::equals).orElse(false)) return false;
        return true;
    }

    // ── stats ────────────────────────────────────────────────────────────────

    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Long> byStatus = new LinkedHashMap<>();
        jdbc.query("SELECT status, count(*) c FROM media_videos GROUP BY status", rs -> { byStatus.put(rs.getString("status"), rs.getLong("c")); });
        out.put("byStatus", byStatus);
        Map<String, Long> rejected = new LinkedHashMap<>();
        jdbc.query("SELECT error_code, count(*) c FROM media_videos WHERE status = 'REJECTED' GROUP BY error_code", rs -> { rejected.put(String.valueOf(rs.getString("error_code")), rs.getLong("c")); });
        out.put("rejectedByCode", rejected);
        jdbc.query("""
                SELECT count(*) n, coalesce(sum(original_size_bytes),0) orig,
                       coalesce(sum((SELECT sum(size_bytes) FROM media_video_renditions r WHERE r.video_id = v.id AND r.processing_version = v.processing_version AND r.packaging = 'mp4')),0) mp4
                  FROM media_videos v WHERE status = 'READY'
                """, rs -> { out.put("readyVideos", rs.getLong("n")); out.put("readyOriginalBytes", rs.getLong("orig")); out.put("readyMp4RenditionBytes", rs.getLong("mp4")); });
        jdbc.query("SELECT count(*) f FROM media_video_renditions WHERE quality_fallback", rs -> { out.put("qualityFallbacks", rs.getLong("f")); });
        jdbc.query("SELECT count(*) f FROM media_video_renditions WHERE size_factor_exceeded", rs -> { out.put("sizeFactorExceeded", rs.getLong("f")); });
        jdbc.query("SELECT count(*) f FROM media_video_renditions WHERE no_gain", rs -> { out.put("noGainRenditions", rs.getLong("f")); });
        jdbc.query("SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM playable_at - created_at)) p50, "
                + "percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM playable_at - created_at)) p95 "
                + "FROM media_videos WHERE playable_at IS NOT NULL", rs -> { out.put("timeToPlayableSecondsP50", rs.getObject("p50")); out.put("timeToPlayableSecondsP95", rs.getObject("p95")); });
        return out;
    }

    // ── mapping ──────────────────────────────────────────────────────────────

    private static MapSqlParameterSource key(UUID id, Lane lane, int ver, String cfg) {
        return new MapSqlParameterSource("id", id).addValue("lane", lane.name()).addValue("ver", ver).addValue("cfg", cfg);
    }

    private static VideoRow map(ResultSet rs) throws SQLException {
        return new VideoRow((UUID) rs.getObject("id"), (UUID) rs.getObject("asset_id"), (UUID) rs.getObject("owner_id"),
                rs.getString("use_case"), rs.getString("surface"), rs.getString("source"), rs.getString("original_key"),
                rs.getString("original_sha256"), lng(rs, "declared_size_bytes"), lng(rs, "original_size_bytes"),
                rs.getString("original_mime"), lng(rs, "duration_ms"), integer(rs, "original_width"), integer(rs, "original_height"),
                rs.getString("strategy"), Status.valueOf(rs.getString("status")), rs.getInt("processing_version"), rs.getString("config_hash"),
                rs.getString("error_code"), rs.getString("error_message"), rs.getInt("attempts"), rs.getInt("progress_pct"),
                integer(rs, "eta_seconds"), rs.getBoolean("cancel_requested"), rs.getObject("playable_at", OffsetDateTime.class),
                rs.getString("poster_key"), rs.getString("hls_master_key"), rs.getLong("view_count"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("processed_at", OffsetDateTime.class), lng(rs, "target_size_bytes"));
    }

    private static Long lng(ResultSet rs, String c) throws SQLException { long v = rs.getLong(c); return rs.wasNull() ? null : v; }
    private static Integer integer(ResultSet rs, String c) throws SQLException { int v = rs.getInt(c); return rs.wasNull() ? null : v; }
    private static Double dbl(ResultSet rs, String c) throws SQLException { double v = rs.getDouble(c); return rs.wasNull() ? null : v; }
    private static String trim(String s, int n) { return s == null ? null : s.length() <= n ? s : s.substring(0, n); }
}
