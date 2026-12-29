package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.media.dto.IngestResult;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.media.service.TempFileMultipartFile;
import ak.dev.nibras.app.media.video.FfmpegArgs;
import ak.dev.nibras.app.media.video.ProbeInfo;
import ak.dev.nibras.app.media.video.ProcessRunner;
import ak.dev.nibras.app.media.video.VideoEngine;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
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
 * Remix side by side (spec §5.1 P3, "Remix"). Behind the creator permission {@code remix} (default OFF).
 *
 * <p>The remixer uploads their clip through the normal upload flow (same limits, same validation), then asks for a
 * remix. A worker composes the original (left) and the clip (right) at the same height with {@code hstack}, keeps
 * the chosen audio ({@code ORIGINAL | MINE | BOTH} via {@code amix}), trims to the shorter of the two (never longer
 * than the original), strips metadata, and publishes the result as a <b>new reel of the remixer</b> through the
 * normal post path — so it is moderated, processed and gated like any reel — with {@code remixOf} attribution
 * ("Remix with @author"). The original creator is notified.</p>
 */
@Slf4j
@Service
public class ReelRemixService {

    public static final Set<String> AUDIO_MODES = Set.of("ORIGINAL", "MINE", "BOTH");
    static final int HEIGHT = 1280;
    static final int MAX_WIDTH = 1080;
    static final int STALE_MINUTES = 30;
    static final int[] CRF_STEPS = {21, 24, 27};

    public record RemixRequest(UUID mediaId, String audio, String caption) { }
    public record Status(UUID remixId, String status, UUID reelId, String error) { }

    private final ReelEngineService engine;
    private final PostByIdRepository posts;
    private final ReelMetaStore meta;
    private final ReelMediaSource source;
    private final ObjectProvider<VideoEngine> video;
    private final ObjectProvider<MediaAssetRepository> assets;
    private final ObjectProvider<MediaIngestService> ingest;
    private final ObjectProvider<CassandraPostService> postService;
    private final ObjectProvider<CassandraNotificationService> notifications;
    private final RateLimiter rateLimiter;
    private final NamedParameterJdbcTemplate jdbc;
    private ExecutorService executor = Executors.newFixedThreadPool(1, r -> {
        Thread t = new Thread(r, "reel-remix");
        t.setDaemon(true);
        return t;
    });

    public ReelRemixService(ReelEngineService engine, PostByIdRepository posts, ReelMetaStore meta, ReelMediaSource source,
                            ObjectProvider<VideoEngine> video, ObjectProvider<MediaAssetRepository> assets,
                            ObjectProvider<MediaIngestService> ingest, ObjectProvider<CassandraPostService> postService,
                            ObjectProvider<CassandraNotificationService> notifications, RateLimiter rateLimiter,
                            NamedParameterJdbcTemplate jdbc) {
        this.engine = engine; this.posts = posts; this.meta = meta; this.source = source; this.video = video;
        this.assets = assets; this.ingest = ingest; this.postService = postService; this.notifications = notifications;
        this.rateLimiter = rateLimiter; this.jdbc = jdbc;
    }

    @PreDestroy
    void stop() { executor.shutdownNow(); }

    void useExecutor(ExecutorService e) { this.executor = e; }

    // ── API ───────────────────────────────────────────────────────────────

    public Status request(UUID viewer, UUID reelId, RemixRequest req) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        engine.single(viewer, reelId).orElseThrow(ReelViewerException::unavailable);
        PostByIdEntity post = posts.findById(reelId).orElseThrow(ReelViewerException::unavailable);
        if (!meta.one(reelId).map(ReelMetaStore.Meta::remixAllowed).orElse(false)) {
            throw new ReelViewerException(HttpStatus.FORBIDDEN, "REMIX_DISABLED", "The creator doesn't allow remixes of this reel.");
        }
        if (req == null || req.mediaId() == null) throw invalid("Upload your clip first.");
        String audio = req.audio() == null ? "BOTH" : req.audio().trim().toUpperCase(Locale.ROOT);
        if (!AUDIO_MODES.contains(audio)) throw invalid("Audio must be ORIGINAL, MINE or BOTH.");
        MediaAssetRepository repo = assets.getIfAvailable();
        MediaAsset clip = repo == null ? null : repo.findById(req.mediaId()).orElse(null);
        if (clip == null || !viewer.equals(clip.getOwnerId()) || clip.getType() == null || !clip.getType().isVideo()) {
            throw invalid("The clip must be a video you uploaded.");
        }
        if (ReelItemEnricher.firstVideoAsset(post) == null) throw invalid("This reel has no video to remix.");
        String caption = req.caption() == null ? null : req.caption().strip();
        if (caption != null && caption.length() > 2200) caption = caption.substring(0, 2200);
        rateLimiter.check("reel-remix", viewer, 5, Duration.ofHours(1));
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO reel_remixes (id, remixer_id, source_reel_id, source_author_id, clip_asset_id, audio_mode, caption, status)
                VALUES (:id, :u, :r, :a, :c, :m, :cap, 'PENDING')
                """, new MapSqlParameterSource().addValue("id", id).addValue("u", viewer).addValue("r", reelId)
                .addValue("a", post.getAuthorId()).addValue("c", req.mediaId()).addValue("m", audio).addValue("cap", caption));
        executor.submit(() -> run(id));
        return new Status(id, "PENDING", null, null);
    }

    /** The remixer's own job only. A job stuck past {@link #STALE_MINUTES} is reported FAILED (the worker died). */
    public Status status(UUID viewer, UUID remixId) {
        if (viewer == null) throw new ReelViewerException(HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "Sign in to continue.");
        Job j = load(remixId);
        if (j == null || !viewer.equals(j.remixer)) throw new ReelViewerException(HttpStatus.NOT_FOUND, "REMIX_NOT_FOUND", "This remix isn't available.");
        if (("PENDING".equals(j.status) || "PROCESSING".equals(j.status))
                && j.updatedAt.isBefore(Instant.now().minus(Duration.ofMinutes(STALE_MINUTES)))) {
            setStatus(remixId, "FAILED", null, "REMIX_TIMEOUT");
            return new Status(remixId, "FAILED", null, "REMIX_TIMEOUT");
        }
        return new Status(remixId, j.status, j.result, j.error);
    }

    // ── the job ───────────────────────────────────────────────────────────

    void run(UUID id) {
        Job j = load(id);
        if (j == null || !"PENDING".equals(j.status)) return;
        if (jdbc.update("UPDATE reel_remixes SET status = 'PROCESSING', updated_at = now() WHERE id = :id AND status = 'PENDING'",
                new MapSqlParameterSource("id", id)) == 0) return;                 // another worker took it
        VideoEngine ve = video.getIfAvailable();
        Path work = null;
        try {
            if (ve == null) throw new IllegalStateException("video engine unavailable");
            PostByIdEntity original = posts.findById(j.sourceReel).orElse(null);
            if (original == null || !meta.one(j.sourceReel).map(ReelMetaStore.Meta::remixAllowed).orElse(false)) {
                setStatus(id, "FAILED", null, "REMIX_DISABLED");                 // revoked or deleted meanwhile
                return;
            }
            String origKey = source.bestKey(ReelItemEnricher.firstVideoAsset(original)).orElse(null);
            String clipKey = source.bestKey(j.clip).orElse(null);
            if (origKey == null || clipKey == null) { setStatus(id, "FAILED", null, "REMIX_SOURCE_INVALID"); return; }
            work = Files.createTempDirectory("reel-remix-");
            Path a = source.fetch(origKey, work, "original.mp4");
            Path b = source.fetch(clipKey, work, "clip.mp4");
            ProbeInfo pa = ve.probe(a), pb = ve.probe(b);
            double dur = Math.min(pa.durationS(), pb.durationS());
            if (!(dur > 0.5)) { setStatus(id, "FAILED", null, "REMIX_SOURCE_INVALID"); return; }
            Path out = work.resolve("remix.mp4");
            boolean ok = false;
            for (int crf : CRF_STEPS) {
                ProcessRunner.Result r = ProcessRunner.run(args(ve.ffmpeg(), a, b, out, dur, j.audio, pa.hasAudio(), pb.hasAudio(), crf),
                        work, 600, null);
                if (!r.ok()) throw new IllegalStateException("ffmpeg failed: " + tail(r.output()));
                if (Files.size(out) <= ReelDownloadService.MAX_BYTES) { ok = true; break; }
            }
            if (!ok) { setStatus(id, "FAILED", null, "REMIX_TOO_LARGE"); return; }
            UUID reel = publish(j, out);
            setStatus(id, "READY", reel, null);
            notifyCreator(j, reel);
        } catch (Exception e) {
            log.warn("[REELS-REMIX] remix {} failed: {}", id, e.getMessage());
            setStatus(id, "FAILED", null, "REMIX_FAILED");
        } finally {
            ReelDownloadService.deleteQuietly(work);
        }
    }

    /** The composed file → the remixer's new reel, through the normal ingest + post path (moderation included). */
    private UUID publish(Job j, Path file) {
        MediaIngestService in = ingest.getIfAvailable();
        CassandraPostService ps = postService.getIfAvailable();
        if (in == null || ps == null) throw new IllegalStateException("post pipeline unavailable");
        IngestResult r = in.ingest(new TempFileMultipartFile(file, "remix.mp4", "video/mp4"), MediaSurface.POST_MEDIA,
                j.remixer, "posts/media");
        try {
            String thumb = r.kind() == MediaKind.VIDEO ? r.thumbnailUrl() : null;
            PostByIdEntity created = ps.createPost(new CassandraPostService.CreatePostCommand(
                    j.remixer, "REEL", "PUBLIC", j.caption, null, null, null, null, null, null, null,
                    List.of(r.url()), List.of("VIDEO"), List.of(r.assetId() == null ? "" : r.assetId().toString()),
                    thumb, null, null));
            meta.setRemixOf(created.getId(), j.remixer, j.sourceReel, j.sourceAuthor);
            return created.getId();
        } catch (RuntimeException e) {
            try { in.rollback(r); } catch (Exception ignored) { /* best effort */ }
            throw e;
        }
    }

    private void notifyCreator(Job j, UUID reel) {
        CassandraNotificationService ns = notifications.getIfAvailable();
        if (ns == null || j.sourceAuthor.equals(j.remixer)) return;
        try {
            String handle = Optional.ofNullable(meta.people(List.of(j.remixer)).get(j.remixer)).map(ReelMetaStore.Person::handle).orElse(null);
            ns.deliverAsync(new CassandraNotificationService.DeliverRequest(j.sourceAuthor, NotificationKind.POST_SHARED,
                    "New remix", (handle == null ? "Someone" : "@" + handle) + " remixed your reel.", j.remixer,
                    "Post", reel, "REEL_REMIXED:" + j.sourceReel));
        } catch (Exception e) {
            log.debug("[REELS-REMIX] notify skipped: {}", e.getMessage());
        }
    }

    /**
     * Argument array. Both inputs are scaled to {@value #HEIGHT}px high (even widths), placed side by side
     * (original left), capped at {@value #MAX_WIDTH}px wide, 30 fps, trimmed to {@code durS}. Audio per mode, falling
     * back to whichever input has sound.
     */
    static List<String> args(String ffmpeg, Path original, Path clip, Path out, double durS, String audioMode,
                             boolean origAudio, boolean clipAudio, int crf) {
        String t = String.format(Locale.ROOT, "%.3f", durS);
        List<String> c = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-nostdin", "-y", "-loglevel", "error",
                "-protocol_whitelist", FfmpegArgs.PROTOCOLS, "-format_whitelist", FfmpegArgs.FORMATS, "-t", t, "-i", original.toString(),
                "-protocol_whitelist", FfmpegArgs.PROTOCOLS, "-format_whitelist", FfmpegArgs.FORMATS, "-t", t, "-i", clip.toString()));
        String v = "[0:v]scale=-2:" + HEIGHT + ":flags=lanczos,setsar=1,fps=30,format=yuv420p[a];"
                + "[1:v]scale=-2:" + HEIGHT + ":flags=lanczos,setsar=1,fps=30,format=yuv420p[b];"
                + "[a][b]hstack=inputs=2[s];[s]scale='min(" + MAX_WIDTH + ",iw)':-2:flags=lanczos,format=yuv420p[v]";
        String mode = audioMode == null ? "BOTH" : audioMode;
        String audioMap = null;
        if ("BOTH".equals(mode) && origAudio && clipAudio) {
            v += ";[0:a][1:a]amix=inputs=2:duration=shortest:dropout_transition=0[aout]";
            audioMap = "[aout]";
        } else if (("ORIGINAL".equals(mode) || "BOTH".equals(mode)) && origAudio) {
            audioMap = "0:a:0";
        } else if (("MINE".equals(mode) || "BOTH".equals(mode)) && clipAudio) {
            audioMap = "1:a:0";
        } else if (origAudio) {
            audioMap = "0:a:0";
        } else if (clipAudio) {
            audioMap = "1:a:0";
        }
        c.addAll(List.of("-filter_complex", v, "-map", "[v]"));
        if (audioMap != null) c.addAll(List.of("-map", audioMap, "-c:a", "aac", "-b:a", "128k", "-ac", "2"));
        c.addAll(List.of("-t", t, "-c:v", "libx264", "-preset", "veryfast", "-crf", String.valueOf(crf), "-profile:v", "high",
                "-movflags", "+faststart", "-map_metadata", "-1", "-map_chapters", "-1", "-sn", "-dn", out.toString()));
        return c;
    }

    // ── rows ──────────────────────────────────────────────────────────────

    private record Job(UUID id, UUID remixer, UUID sourceReel, UUID sourceAuthor, UUID clip, String audio, String caption,
                       String status, UUID result, String error, Instant updatedAt) { }

    private Job load(UUID id) {
        List<Job> r = jdbc.query("SELECT * FROM reel_remixes WHERE id = :id", new MapSqlParameterSource("id", id),
                (rs, i) -> new Job(rs.getObject("id", UUID.class), rs.getObject("remixer_id", UUID.class),
                        rs.getObject("source_reel_id", UUID.class), rs.getObject("source_author_id", UUID.class),
                        rs.getObject("clip_asset_id", UUID.class), rs.getString("audio_mode"), rs.getString("caption"),
                        rs.getString("status"), rs.getObject("result_reel_id", UUID.class), rs.getString("error_code"),
                        rs.getTimestamp("updated_at").toInstant()));
        return r.isEmpty() ? null : r.get(0);
    }

    private void setStatus(UUID id, String status, UUID reel, String error) {
        jdbc.update("UPDATE reel_remixes SET status = :s, result_reel_id = COALESCE(:r, result_reel_id), error_code = :e, updated_at = now() WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("s", status).addValue("r", reel).addValue("e", error));
    }

    /** Account erasure: the user's remix jobs (the remix reels themselves go with their posts). */
    public void erase(UUID user) {
        jdbc.update("DELETE FROM reel_remixes WHERE remixer_id = :u", new MapSqlParameterSource("u", user));
    }

    private static ReelViewerException invalid(String msg) {
        return new ReelViewerException(HttpStatus.UNPROCESSABLE_ENTITY, "REMIX_SOURCE_INVALID", msg);
    }

    private static String tail(String s) {
        if (s == null) return "";
        return s.length() > 300 ? s.substring(s.length() - 300) : s;
    }
}
