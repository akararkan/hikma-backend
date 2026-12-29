package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.media.video.FfmpegArgs;
import ak.dev.nibras.app.media.video.ProbeInfo;
import ak.dev.nibras.app.media.video.ProcessRunner;
import ak.dev.nibras.app.media.video.VideoEngine;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Watermarked downloads (spec §5.1 P3 "Download — only if the creator allows; add a watermark with the creator's
 * handle"). Built behind the creator permission {@code download} (default OFF).
 *
 * <ul>
 *   <li>The copy is made once per (reel, source rendition) from the best progressive MP4, with a
 *       "@handle · Nibras" watermark, metadata stripped, {@code +faststart}, at most 30 MiB.</li>
 *   <li>It lives under the private {@code downloads/} prefix (refused by the public media proxy) and is handed out only
 *       as a short-lived presigned URL, after the same visibility check as the viewer.</li>
 *   <li>Turning the permission off deletes the cached copies at once.</li>
 * </ul>
 */
@Slf4j
@Service
public class ReelDownloadService {

    public static final long MAX_BYTES = 31_457_280L;              // the platform's 30 MiB video cap
    static final int URL_MINUTES = 10;
    static final int STALE_MINUTES = 15;
    static final int[] CRF_STEPS = {20, 23, 26};

    public record Status(UUID jobId, String status, String url, Instant expiresAt, String error) { }

    private final ReelEngineService engine;
    private final PostByIdRepository posts;
    private final ReelMetaStore meta;
    private final ReelMediaSource source;
    private final ObjectProvider<VideoEngine> video;
    private final ObjectProvider<S3StorageService> storage;
    private final RateLimiter rateLimiter;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectProvider<ReelViewerService> viewerService;
    /** Create flow: the per-post "allow download" choice, and the private-account gate. Absent in unit tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<ak.dev.nibras.app.create.postsettings.PostSettingsService> postSettings;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privacy;

    private ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "reel-download");
        t.setDaemon(true);
        return t;
    });

    public ReelDownloadService(ReelEngineService engine, PostByIdRepository posts, ReelMetaStore meta, ReelMediaSource source,
                               ObjectProvider<VideoEngine> video, ObjectProvider<S3StorageService> storage,
                               RateLimiter rateLimiter, NamedParameterJdbcTemplate jdbc, ObjectProvider<ReelViewerService> viewerService) {
        this.engine = engine; this.posts = posts; this.meta = meta; this.source = source; this.video = video;
        this.storage = storage; this.rateLimiter = rateLimiter; this.jdbc = jdbc; this.viewerService = viewerService;
    }

    @PostConstruct
    void wire() {
        ReelViewerService vs = viewerService.getIfAvailable();
        if (vs != null) vs.onDownloadRevoked(this::revoke);
    }

    @PreDestroy
    void stop() { executor.shutdownNow(); }

    /** Tests run the job inline. */
    void useExecutor(ExecutorService e) { this.executor = e; }

    // ── API ───────────────────────────────────────────────────────────────

    public Status request(UUID viewer, UUID reelId) {
        Ctx c = allowed(viewer, reelId);
        String key = source.bestKey(c.asset).orElseThrow(() -> new ReelViewerException(HttpStatus.CONFLICT, "DOWNLOAD_NOT_READY",
                "This reel is still being processed. Try again in a moment."));
        Row row = find(reelId, key);
        if (row != null && "READY".equals(row.status)) return ready(row);
        if (row != null && "PENDING".equals(row.status) && row.updatedAt.isAfter(Instant.now().minus(Duration.ofMinutes(STALE_MINUTES)))) {
            return new Status(row.id, "PENDING", null, null, null);
        }
        rateLimiter.check("reel-download", viewer, 10, Duration.ofHours(1));
        UUID id = row != null ? row.id : UUID.randomUUID();
        if (row == null) {
            int n = jdbc.update("""
                    INSERT INTO reel_downloads (id, reel_id, source_key, status) VALUES (:id, :r, :k, 'PENDING')
                    ON CONFLICT (reel_id, source_key) DO NOTHING
                    """, new MapSqlParameterSource().addValue("id", id).addValue("r", reelId).addValue("k", key));
            if (n == 0) {                                              // someone else started it a moment ago
                Row other = find(reelId, key);
                return other == null ? new Status(id, "PENDING", null, null, null)
                        : "READY".equals(other.status) ? ready(other) : new Status(other.id, other.status, null, null, other.error);
            }
        } else {
            jdbc.update("UPDATE reel_downloads SET status = 'PENDING', error_code = NULL, updated_at = now() WHERE id = :id",
                    new MapSqlParameterSource("id", id));
        }
        String handle = c.handle;
        UUID finalId = id;
        executor.submit(() -> build(finalId, reelId, key, handle));
        return new Status(id, "PENDING", null, null, null);
    }

    public Status status(UUID viewer, UUID reelId) {
        Ctx c = allowed(viewer, reelId);
        Optional<String> key = source.bestKey(c.asset);
        Row row = key.map(k -> find(reelId, k)).orElse(null);
        if (row == null) return new Status(null, "NONE", null, null, null);
        if ("READY".equals(row.status)) return ready(row);
        return new Status(row.id, row.status, null, null, row.error);
    }

    /** Permission revoked (or reel deleted): drop every cached copy. */
    public void revoke(UUID reelId) {
        S3StorageService s3 = storage.getIfAvailable();
        List<String> keys = jdbc.query("SELECT storage_key FROM reel_downloads WHERE reel_id = :r AND storage_key IS NOT NULL",
                new MapSqlParameterSource("r", reelId), (rs, i) -> rs.getString(1));
        for (String k : keys) {
            try { if (s3 != null) s3.delete(k); } catch (Exception e) { log.debug("[REELS-DOWNLOAD] delete {} failed: {}", k, e.getMessage()); }
        }
        jdbc.update("DELETE FROM reel_downloads WHERE reel_id = :r", new MapSqlParameterSource("r", reelId));
    }

    // ── the job ───────────────────────────────────────────────────────────

    void build(UUID id, UUID reelId, String sourceKey, String handle) {
        VideoEngine ve = video.getIfAvailable();
        S3StorageService s3 = storage.getIfAvailable();
        Path work = null;
        try {
            if (ve == null || s3 == null) throw new IllegalStateException("video engine or storage unavailable");
            work = Files.createTempDirectory("reel-dl-");
            Path src = source.fetch(sourceKey, work, "source.mp4");
            ProbeInfo p = ve.probe(src);
            Path wm = Watermark.render(handle, p.width() > 0 ? p.width() : 720, work.resolve("wm.png"));
            Path out = work.resolve("download.mp4");
            boolean ok = false;
            for (int crf : CRF_STEPS) {
                ProcessRunner.Result r = ProcessRunner.run(args(ve.ffmpeg(), src, wm, out, crf, p.hasAudio()), work, 300, null);
                if (!r.ok()) throw new IllegalStateException("ffmpeg failed: " + tail(r.output()));
                if (Files.size(out) <= MAX_BYTES) { ok = true; break; }
            }
            if (!ok) { fail(id, "DOWNLOAD_TOO_LARGE"); return; }
            String key = "downloads/reels/" + reelId + "/" + id + ".mp4";
            s3.putFile(out, key, "video/mp4");
            long size = Files.size(out);
            int n = jdbc.update("""
                    UPDATE reel_downloads SET status = 'READY', storage_key = :k, size_bytes = :s, error_code = NULL, updated_at = now()
                     WHERE id = :id
                    """, new MapSqlParameterSource().addValue("id", id).addValue("k", key).addValue("s", size));
            if (n == 0) {                                              // revoked while we worked: leave nothing behind
                try { s3.delete(key); } catch (Exception ignored) { /* best effort */ }
            }
        } catch (Exception e) {
            log.warn("[REELS-DOWNLOAD] reel {} failed: {}", reelId, e.getMessage());
            fail(id, "DOWNLOAD_FAILED");
        } finally {
            deleteQuietly(work);
        }
    }

    /** Argument array: source + watermark → H.264/AAC MP4, watermark bottom-end, metadata stripped. */
    static List<String> args(String ffmpeg, Path src, Path wm, Path out, int crf, boolean audio) {
        List<String> c = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-nostdin", "-y", "-loglevel", "error",
                "-protocol_whitelist", FfmpegArgs.PROTOCOLS, "-format_whitelist", FfmpegArgs.FORMATS, "-i", src.toString(),
                "-protocol_whitelist", FfmpegArgs.PROTOCOLS, "-i", wm.toString(),
                "-filter_complex", "[0:v]scale=trunc(iw/2)*2:trunc(ih/2)*2,setsar=1[base];[base][1:v]overlay=W-w-24:H-h-48:format=auto,format=yuv420p[v]",
                "-map", "[v]"));
        if (audio) { c.add("-map"); c.add("0:a:0?"); c.add("-c:a"); c.add("aac"); c.add("-b:a"); c.add("128k"); }
        c.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-crf", String.valueOf(crf), "-profile:v", "high",
                "-movflags", "+faststart", "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn", out.toString()));
        return c;
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private record Ctx(UUID asset, String handle) { }

    /** Visible to the viewer AND (creator, or the creator allowed downloads). */
    private Ctx allowed(UUID viewer, UUID reelId) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        PostByIdEntity post = posts.findById(reelId).orElseThrow(ReelViewerException::unavailable);
        boolean reel = "REEL".equalsIgnoreCase(post.getPostType());
        boolean own = viewer.equals(post.getAuthorId());
        boolean allowed;
        if (reel) {
            engine.single(viewer, reelId).orElseThrow(ReelViewerException::unavailable);
            allowed = own || meta.one(reelId).map(ReelMetaStore.Meta::downloadAllowed).orElse(false);
        } else {
            // A photo/video POST (Create flow, docs/create/CREATE_FLOW.md 6.1): visible to this viewer, and the creator allowed it.
            requireVisiblePost(viewer, post, own);
            ak.dev.nibras.app.create.postsettings.PostSettingsService ps = postSettings == null ? null : postSettings.getIfAvailable();
            allowed = own || (ps != null && ps.allowDownload(reelId));
        }
        if (!allowed) throw new ReelViewerException(HttpStatus.FORBIDDEN, "DOWNLOAD_DISABLED", "The creator doesn't allow downloads of this " + (reel ? "reel" : "post") + ".");
        UUID asset = ReelItemEnricher.firstVideoAsset(post);
        if (asset == null) throw new ReelViewerException(HttpStatus.CONFLICT, "DOWNLOAD_NOT_READY", "This reel has no downloadable video.");
        ReelMetaStore.Person author = meta.people(List.of(post.getAuthorId())).get(post.getAuthorId());
        return new Ctx(asset, author == null ? null : author.handle());
    }

    /** Published, public (or the author's own), and from an account this viewer may see. Anything else is "not available". */
    private void requireVisiblePost(UUID viewer, PostByIdEntity post, boolean own) {
        String status = post.getStatus() == null ? "PUBLISHED" : post.getStatus().toUpperCase(java.util.Locale.ROOT);
        boolean publicPost = "PUBLIC".equalsIgnoreCase(post.getVisibility());
        boolean ok = "PUBLISHED".equals(status) && (own || publicPost);
        if (ok && !own && privacy != null) ok = privacy.canSee(viewer, post.getAuthorId());
        if (!ok) throw new ReelViewerException(HttpStatus.NOT_FOUND, "POST_UNAVAILABLE", "This post isn't available.");
    }

    private record Row(UUID id, String status, String storageKey, String error, Instant updatedAt) { }

    private Row find(UUID reelId, String key) {
        List<Row> r = jdbc.query("SELECT id, status, storage_key, error_code, updated_at FROM reel_downloads WHERE reel_id = :r AND source_key = :k",
                new MapSqlParameterSource().addValue("r", reelId).addValue("k", key),
                (rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getString("status"), rs.getString("storage_key"),
                        rs.getString("error_code"), rs.getTimestamp("updated_at").toInstant()));
        return r.isEmpty() ? null : r.get(0);
    }

    private Status ready(Row row) {
        S3StorageService s3 = storage.getIfAvailable();
        if (s3 == null || row.storageKey == null) return new Status(row.id, "PENDING", null, null, null);
        return new Status(row.id, "READY", s3.getPreSignedUrl(row.storageKey, URL_MINUTES),
                Instant.now().plus(Duration.ofMinutes(URL_MINUTES)), null);
    }

    private void fail(UUID id, String code) {
        jdbc.update("UPDATE reel_downloads SET status = 'FAILED', error_code = :c, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("c", code));
    }

    private static String tail(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(s.length() - 300) : s;
    }

    static void deleteQuietly(Path dir) {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { } });
        } catch (Exception ignored) { /* temp cleanup */ }
    }
}
