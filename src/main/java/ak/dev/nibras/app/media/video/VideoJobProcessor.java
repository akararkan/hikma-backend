package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Plan;
import ak.dev.nibras.app.media.video.VideoModel.RateMode;
import ak.dev.nibras.app.media.video.VideoModel.RungPlan;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * One job of one lane, end to end (spec §10). Orchestration only: every decision lives in the pure modules next to it
 * ({@link VideoPlanner}, {@link QualitySearch}, {@link HlsMaster}, {@link VideoLimits}) and every encode in {@link RungEncoder}.
 *
 * <pre>
 *  claim (exactly once) → download the private original → re-check its size → probe + validate by CONTENT → plan
 *    FAST    : first playable rung → upload → poster → master → PLAYABLE   (status PARTIAL)
 *    ENHANCE : top rung at the slow preset + the rest of the ladder → packaging → master    (status READY)
 *    PROMOTION: AV1 for popular videos, only if it passes the same gate and is clearly smaller
 *  finally: the per-job work directory is deleted, whatever happened.
 * </pre>
 *
 * Permanent failures REJECT the video (no retries); transient ones release the claim and propagate so the queue's
 * retry / dead-letter policy applies. A deleted video cancels the encode (the ffmpeg process tree is killed).
 */
@Slf4j
@Component
public class VideoJobProcessor {

    private final VideoProperties props;
    private final VideoStore store;
    private final VideoEngine engine;
    private final RungEncoder encoder;
    private final S3StorageService storage;
    private final VideoBridge bridge;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public VideoJobProcessor(VideoProperties props, VideoStore store, VideoEngine engine, RungEncoder encoder, S3StorageService storage,
                             VideoBridge bridge, ObjectMapper mapper, MeterRegistry meters) {
        this.props = props; this.store = store; this.engine = engine; this.encoder = encoder; this.storage = storage;
        this.bridge = bridge; this.mapper = mapper; this.meters = meters;
    }

    private record Prepared(Path src, ProbeInfo probe, Plan plan, long size) { }

    // ═════════════════════════════════════════════════════════════════════════

    public void process(VideoJob job, String workerId) {
        Lane lane = Lane.valueOf(job.lane());
        VideoRow row = store.find(job.videoId()).orElse(null);
        if (row == null) { log.debug("[VIDEO] {} gone — dropping the job", job.videoId()); return; }
        if (row.status() == Status.REJECTED) return;
        if (row.processingVersion() != job.processingVersion() || !row.configHash().equals(job.configHash())) {
            log.info("[VIDEO] stale {} job for {} (v{} / {}), row is v{} / {}", lane, row.id(), job.processingVersion(), job.configHash(), row.processingVersion(), row.configHash());
            return;
        }
        if (!props.configHash().equals(job.configHash()))
            throw VideoFailure.transientFailure("CONFIG_MISMATCH", "worker config " + props.configHash() + " ≠ job config " + job.configHash());
        if (row.cancelRequested()) { store.finishJob(row.id(), lane, job.processingVersion(), job.configHash(), "CANCELLED", "cancelled"); return; }
        if (!store.claim(row.id(), lane, job.processingVersion(), job.configHash(), workerId, props.getClaimTimeoutSeconds())) {
            log.debug("[VIDEO] {} {} already claimed or done — duplicate delivery ignored", lane, row.id());
            meters.counter("video.jobs.duplicate", "lane", lane.name()).increment();
            return;
        }

        long t0 = System.currentTimeMillis();
        Path work = null;
        BooleanSupplier cancelled = () -> store.cancelRequested(row.id());
        try {
            work = newWorkDir(row.id());
            Prepared pre = prepare(row, work, lane == Lane.FAST);
            switch (lane) {
                case FAST -> runFast(row, pre, work, cancelled, t0);
                case ENHANCE -> runEnhance(row, pre, work, cancelled, t0);
                case PROMOTION -> runPromotion(row, pre, work, cancelled);
            }
            store.finishJob(row.id(), lane, job.processingVersion(), job.configHash(), "DONE", null);
            afterLane(row, lane);
            meters.timer("video.job.duration", "lane", lane.name()).record(java.time.Duration.ofMillis(System.currentTimeMillis() - t0));
        } catch (VideoFailure.Cancelled c) {
            store.finishJob(row.id(), lane, job.processingVersion(), job.configHash(), "CANCELLED", "cancelled");
            log.info("[VIDEO] {} {} cancelled — encode stopped, temp files removed", lane, row.id());
        } catch (VideoRejectedException rej) {
            reject(row, lane, job, rej.videoCode().name(), rej.getMessage());
        } catch (VideoFailure f) {
            if (f.permanent()) reject(row, lane, job, f.code(), f.getMessage());
            else { store.requeueJob(row.id(), lane, job.processingVersion(), job.configHash(), f.code()); throw f; }
        } catch (RuntimeException e) {
            store.requeueJob(row.id(), lane, job.processingVersion(), job.configHash(), e.getClass().getSimpleName());
            throw VideoFailure.transientFailure("UNEXPECTED", e.toString(), e);
        } finally {
            deleteTree(work);
        }
    }

    // ── prepare: download, re-check, probe, validate, plan ───────────────────

    private Prepared prepare(VideoRow row, Path work, boolean recordProbe) {
        Path src = work.resolve("source.bin");
        boolean upload = "UPLOAD".equals(row.source());
        long limit = props.maxUploadBytesFor(row.useCase());
        long size = download(row.originalKey(), src, upload && props.getLimits().isEnforce() ? limit : Long.MAX_VALUE);
        String sha = sha256(src);
        if (row.originalSha256() != null && !row.originalSha256().equalsIgnoreCase(sha))
            throw VideoFailure.permanent("INVALID_VIDEO", "the stored original does not match its recorded hash");
        if (row.originalSha256() == null) store.setSha(row.id(), sha, size);
        if (upload && row.declaredSizeBytes() != null && row.declaredSizeBytes() != size && row.declaredSizeBytes() > 0 && recordProbe) {
            // The client declared one size and sent another (spec §3.2). A larger-than-limit object was already refused above.
            log.info("[VIDEO] {} declared {} bytes but stored {}", row.id(), row.declaredSizeBytes(), size);
            if (size > row.declaredSizeBytes()) throw VideoRejectedException.sizeMismatch(row.declaredSizeBytes(), size);
        }
        ProbeInfo p = engine.probe(src);
        engine.validate(p, row.useCase());
        if (!FfmpegArgs.canToneMap(p, engine.caps()))
            throw VideoFailure.transientFailure("HDR_TONEMAP_UNAVAILABLE", "this ffmpeg build cannot tone-map PQ HDR (needs zscale)");
        Plan plan = VideoPlanner.plan(p, row.useCase(), row.targetSizeBytes(), size, props);
        if (plan.unreachable()) {
            throw new VideoRejectedException(VideoErrorCode.TARGET_UNREACHABLE, plan.smallestQualityBytes(), row.targetSizeBytes(), "smallest quality-preserving size is " + plan.smallestQualityBytes() + " bytes");
        }
        if (recordProbe) {
            advance(row.id(), Status.VALIDATING);
            try { store.setProbe(row.id(), p, plan.strategy().name(), mapper.writeValueAsString(planSummary(plan)), contentClass(p)); }
            catch (Exception e) { log.debug("[VIDEO] plan summary not stored: {}", e.getMessage()); }
            advance(row.id(), Status.PLANNING);
            advance(row.id(), Status.PROCESSING);
            store.setProgress(row.id(), 5, null);
        }
        return new Prepared(src, p, plan, size);
    }

    // ── lanes ────────────────────────────────────────────────────────────────

    private void runFast(VideoRow row, Prepared pre, Path work, BooleanSupplier cancelled, long t0) {
        RungEncoder.Ctx ctx = ctx(row, pre, work, cancelled);
        List<RungPlan> mine = pre.plan().rungs().stream().filter(r -> r.lane() == Lane.FAST).toList();
        int done = produce(row, pre, ctx, mine, t0, 0, pre.plan().rungs().size());
        pickPoster(row, pre, work, cancelled);
        if (done > 0) {
            writeMaster(row);
            store.markPlayable(row.id());
        }
    }

    private void runEnhance(VideoRow row, Prepared pre, Path work, BooleanSupplier cancelled, long t0) {
        RungEncoder.Ctx ctx = ctx(row, pre, work, cancelled);
        List<RungPlan> mine = pre.plan().rungs().stream().filter(r -> r.lane() == Lane.ENHANCE).toList();
        if (mine.isEmpty()) return;                                   // single rendition / remux: the fast lane did it all
        long fastCount = pre.plan().rungs().stream().filter(r -> r.lane() == Lane.FAST).count();
        produce(row, pre, ctx, mine, t0, (int) fastCount, pre.plan().rungs().size());
        writeMaster(row);
    }

    private void runPromotion(VideoRow row, Prepared pre, Path work, BooleanSupplier cancelled) {
        RungEncoder.Ctx ctx = ctx(row, pre, work, cancelled);
        Map<Integer, RenditionRow> h264 = new HashMap<>();
        for (RenditionRow r : store.renditions(row.id(), row.processingVersion()))
            if (r.packaging().equals("mp4") && !r.codec().equals("av1")) h264.put(r.rung(), r);
        for (RungPlan r : pre.plan().rungs()) {
            RenditionRow base = h264.get(r.rung());
            if (base == null) continue;
            Optional<RungEncoder.Outcome> o = encoder.encodeAv1(ctx, r, base.sizeBytes());
            o.ifPresent(out -> publish(row, pre, out, work, cancelled));
        }
        writeMaster(row);
    }

    private int produce(VideoRow row, Prepared pre, RungEncoder.Ctx ctx, List<RungPlan> rungs, long t0, int alreadyDone, int total) {
        int produced = 0, i = alreadyDone;
        for (RungPlan r : rungs) {
            Optional<RungEncoder.Outcome> o = encoder.encode(ctx, r);
            i++;
            if (o.isPresent() && !r.top() && !addsValue(row, o.get())) {
                log.info("[VIDEO] {} rung {} ({} B) is not smaller than the remuxed top rung — left out (adds nothing to the ladder)", row.id(), r.rung(), o.get().bytes());
                o = Optional.empty();
            }
            if (o.isPresent()) {
                publish(row, pre, o.get(), ctx.work(), ctx.cancelled());
                produced++;
            }
            int pct = 5 + (int) (90.0 * i / Math.max(1, total));
            long elapsed = (System.currentTimeMillis() - t0) / 1000;
            Integer eta = pct > 5 ? (int) (elapsed * (100.0 - pct) / Math.max(1, pct - 5)) : null;
            store.setProgress(row.id(), pct, eta);
        }
        return produced;
    }

    /** Only meaningful when the top rendition is a remux (an efficient source): then a lower rung must be clearly smaller to be worth listing. */
    private boolean addsValue(VideoRow row, RungEncoder.Outcome lower) {
        for (RenditionRow t : store.renditions(row.id(), row.processingVersion())) {
            if (t.packaging().equals("mp4") && t.rateMode().equals(RateMode.REMUX.name()) && t.rung() > lower.rung().rung()) {
                return VideoPlanner.ladderRungAddsValue(t.sizeBytes(), lower.bytes(), props.getSizePolicy().getNoGainThreshold());
            }
        }
        return true;
    }

    // ── publish one rung: MP4 + HLS packaging + rows ─────────────────────────

    private void publish(VideoRow row, Prepared pre, RungEncoder.Outcome o, Path work, BooleanSupplier cancelled) {
        RungPlan r = o.rung();
        String codec = o.codec();
        String mp4Key = VideoKeys.mp4(row.id(), row.processingVersion(), r.rung(), codec);
        storage.putFile(o.file(), mp4Key, "video/mp4");
        long audioBps = pre.probe().hasAudio() ? (r.audioCopy() && o.mode() == RateMode.REMUX ? Math.max(pre.probe().aBitrate(), 0) : r.audioKbps() * 1000L) : 0;
        store.upsertRendition(new RenditionRow(row.id(), row.processingVersion(), r.rung(), codec, "mp4", r.width(), r.height(), r.fps(),
                o.videoKbps() * 1000, audioBps, o.audioCopied(), o.bytes(), o.mode().name(), o.crf() == null ? null : o.crf().doubleValue(),
                o.preset(), o.vmafMean() == null ? null : "vmaf", o.vmafMean(), o.vmafP1(), o.noGain(), o.qualityFallback(), mp4Key, o.encodeMs(),
                o.sizeFactorExceeded()));
        meters.counter("video.rendition.bytes", "codec", codec, "rate_mode", o.mode().name()).increment(o.bytes());
        if (o.qualityFallback()) meters.counter("video.quality.fallback").increment();
        if (o.vmafMean() != null) meters.summary("video.quality.vmaf", "rung", String.valueOf(r.rung())).record(o.vmafMean());

        if (props.getHls().isEnabled()) {
            try {
                if (o.mode() == RateMode.REMUX && engine.maxKeyframeGap(o.file(), pre.probe().durationS()) > props.getHls().getMaxRemuxKeyframeGapSeconds()) {
                    log.info("[VIDEO] {} rung {}: remuxed GOP is irregular — progressive MP4 only, left out of the HLS ladder", row.id(), r.rung());
                    return;
                }
                Path dir = Files.createDirectories(work.resolve("hls_" + r.rung() + "_" + codec));
                ProcessRunner.Result res = engine.exec(FfmpegArgs.hlsFmp4(engine.ffmpeg(), o.file(), props.getHls().getSegmentSeconds()), dir, 300, cancelled);
                Path playlist = dir.resolve("playlist.m3u8");
                if (!res.ok() || !Files.exists(playlist)) {
                    log.warn("[VIDEO] {} rung {}: HLS packaging failed — progressive MP4 still serves: {}", row.id(), r.rung(), VideoEngine.tail(res.output()));
                    return;
                }
                String hlsDir = VideoKeys.hlsDir(row.id(), row.processingVersion(), r.rung(), codec);
                long total = uploadDir(dir, hlsDir);
                store.upsertRendition(new RenditionRow(row.id(), row.processingVersion(), r.rung(), codec, "hls_cmaf", r.width(), r.height(), r.fps(),
                        o.videoKbps() * 1000, audioBps, o.audioCopied(), total, o.mode().name(), o.crf() == null ? null : o.crf().doubleValue(),
                        o.preset(), o.vmafMean() == null ? null : "vmaf", o.vmafMean(), o.vmafP1(), o.noGain(), o.qualityFallback(), hlsDir + "playlist.m3u8", o.encodeMs(),
                        o.sizeFactorExceeded()));
            } catch (VideoFailure.Cancelled c) {
                throw c;
            } catch (Exception e) {
                log.warn("[VIDEO] {} rung {}: HLS step failed (progressive MP4 intact): {}", row.id(), r.rung(), e.toString());
            }
        }
    }

    private long uploadDir(Path dir, String keyPrefix) throws java.io.IOException {
        long total = 0;
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) { ds.forEach(files::add); }
        files.sort(Comparator.comparing((Path p) -> p.getFileName().toString().endsWith(".m3u8") ? 1 : 0).thenComparing(p -> p.getFileName().toString()));
        for (Path f : files) {                                         // playlist last: a reader never resolves it to missing segments
            String name = f.getFileName().toString();
            storage.putFile(f, keyPrefix + name, name.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : name.endsWith(".m4s") ? "video/iso.segment" : "video/mp4");
            total += Files.size(f);
        }
        return total;
    }

    /** Rebuilds the master from whatever HLS renditions exist now (so a later lane only ever adds variants). */
    private void writeMaster(VideoRow row) {
        List<HlsMaster.Entry> entries = new ArrayList<>();
        double dur = Optional.ofNullable(store.find(row.id()).map(VideoRow::durationMs).orElse(null)).map(ms -> ms / 1000.0).orElse(0.0);
        String prefix = VideoKeys.hlsMaster(row.id(), row.processingVersion());
        String base = prefix.substring(0, prefix.length() - "master.m3u8".length());
        for (RenditionRow r : store.renditions(row.id(), row.processingVersion())) {
            if (!r.packaging().equals("hls_cmaf")) continue;
            String rel = r.storageKey().startsWith(base) ? r.storageKey().substring(base.length()) : r.storageKey();
            long avg = dur > 0 ? (long) (r.sizeBytes() * 8 / dur) : 0;
            entries.add(new HlsMaster.Entry(r.rung(), r.codec().equals("av1") ? "av1" : "h264", r.width(), r.height(), r.fps() == null ? 0 : r.fps(),
                    r.videoBitrate() == null ? 0 : r.videoBitrate(), r.audioBitrate() == null ? 0 : r.audioBitrate(), avg,
                    r.audioBitrate() != null && r.audioBitrate() > 0, rel));
        }
        if (entries.isEmpty()) return;
        storage.putBytes(HlsMaster.build(entries).getBytes(java.nio.charset.StandardCharsets.UTF_8), prefix, "application/vnd.apple.mpegurl");
        store.setHlsMaster(row.id(), prefix);
    }

    // ── poster ───────────────────────────────────────────────────────────────

    private void pickPoster(VideoRow row, Prepared pre, Path work, BooleanSupplier cancelled) {
        try {
            VideoProperties.Poster cfg = props.getPoster();
            double window = Math.min(cfg.getWindowSeconds(), Math.max(0.5, pre.probe().durationS() * 0.9));
            int n = Math.max(1, cfg.getCandidates());
            double bestScore = Double.NEGATIVE_INFINITY;
            Path best = null;
            for (int i = 0; i < n; i++) {
                double at = Math.min(window * (i + 0.5) / n, Math.max(0, pre.probe().durationS() - 0.1));
                Path out = work.resolve("poster_" + i + ".jpg");
                ProcessRunner.Result r = engine.exec(FfmpegArgs.posterFrame(engine.ffmpeg(), pre.src(), out, at, 1280), work, 60, cancelled);
                if (!r.ok() || !Files.exists(out)) continue;
                BufferedImage img = ImageIO.read(out.toFile());
                if (img == null) continue;
                double s = PosterPicker.score(img).value(cfg.getBlackLumaMax());
                if (s > bestScore) { bestScore = s; best = out; }
            }
            if (best == null) return;
            byte[] jpeg = Files.readAllBytes(best);
            String key = VideoKeys.poster(row.id(), row.processingVersion());
            storage.putBytes(jpeg, key, "image/jpeg");
            store.setPoster(row.id(), key, bridge.handOffPoster(row, jpeg));
        } catch (VideoFailure.Cancelled c) {
            throw c;
        } catch (Exception e) {
            log.warn("[VIDEO] poster for {} failed (the video is unaffected): {}", row.id(), e.toString());
        }
    }

    // ── status after a lane ──────────────────────────────────────────────────

    private void afterLane(VideoRow row, Lane lane) {
        if (lane == Lane.PROMOTION) return;
        List<RenditionRow> rens = store.renditions(row.id(), row.processingVersion());
        boolean anyPlayable = rens.stream().anyMatch(r -> r.packaging().equals("mp4"));
        boolean bothDone = store.allJobsDone(row.id(), row.processingVersion(), row.configHash(), List.of(Lane.FAST, Lane.ENHANCE));
        if (bothDone) {
            if (anyPlayable) {
                store.cas(row.id(), EnumSet.of(Status.PROCESSING, Status.PARTIAL), Status.READY, null, null, 0);
                store.setProgress(row.id(), 100, 0);
                VideoRow fresh = store.find(row.id()).orElse(row);
                bridge.expose(fresh, true);
            } else {
                store.cas(row.id(), EnumSet.of(Status.PROCESSING, Status.PARTIAL), Status.FAILED, "NO_RENDITION", "No rendition could be produced.", 0);
            }
        } else if (lane == Lane.FAST && anyPlayable) {
            store.cas(row.id(), EnumSet.of(Status.PROCESSING), Status.PARTIAL, null, null, 0);
            bridge.expose(store.find(row.id()).orElse(row), false);
        }
    }

    private void reject(VideoRow row, Lane lane, VideoJob job, String code, String message) {
        log.warn("[VIDEO] {} {} rejected: {} — {}", lane, row.id(), code, message);
        // PARTIAL → REJECTED is not a legal move (§10.2: PARTIAL → READY | FAILED): a video that already plays and then hits a
        // permanent error in a later lane is FAILED, and keeps the renditions it has.
        if (!store.cas(row.id(), EnumSet.of(Status.UPLOADED, Status.VALIDATING, Status.PLANNING, Status.PROCESSING), Status.REJECTED, code, message, 0)) {
            store.cas(row.id(), EnumSet.of(Status.PARTIAL), Status.FAILED, code, message, 0);
        }
        for (Lane l : Lane.values()) store.finishJob(row.id(), l, job.processingVersion(), job.configHash(), "REJECTED", code);
        bridge.failAsset(row, message);
        meters.counter("video.rejected", "code", code).increment();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private void advance(UUID id, Status to) {
        Set<Status> from = EnumSet.noneOf(Status.class);
        for (Status s : Status.values()) if (s != to && s != Status.READY && s != Status.REJECTED && s != Status.FAILED && s.canMoveTo(to)) from.add(s);
        if (!from.isEmpty()) store.cas(id, from, to, null, null, 0);
    }

    private RungEncoder.Ctx ctx(VideoRow row, Prepared pre, Path work, BooleanSupplier cancelled) {
        double dur = Math.max(1, pre.probe().durationS());
        int timeout = (int) Math.min(props.getLimits().getJobHardCeilingSeconds(),
                Math.max(props.getLimits().getJobTimeoutMinSeconds(), props.getLimits().getJobTimeoutFactor() * dur));
        return new RungEncoder.Ctx(pre.src(), pre.probe(), pre.plan(), work, timeout, cancelled, pre.size());
    }

    private long download(String key, Path to, long maxBytes) {
        if (key == null) throw VideoFailure.permanent("INVALID_VIDEO", "no original recorded");
        S3StorageService.S3ObjectStream s;
        try { s = storage.getObject(key); }
        catch (RuntimeException e) { throw VideoFailure.transientFailure("STORAGE_READ", "cannot read the original: " + e.getMessage(), e); }
        if (s == null || s.inputStream() == null) throw VideoFailure.permanent("INVALID_VIDEO", "the original is missing from storage");
        long total = 0;
        try (InputStream in = s.inputStream(); OutputStream out = Files.newOutputStream(to)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) throw VideoRejectedException.tooLarge(maxBytes, total);   // defence in depth: the worker re-checks
                out.write(buf, 0, n);
            }
        } catch (VideoRejectedException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw VideoFailure.transientFailure("STORAGE_READ", "download failed: " + e.getMessage(), e);
        }
        return total;
    }

    private Path newWorkDir(UUID id) {
        try {
            String base = props.getWorker().getTmpDir();
            if (base != null && !base.isBlank()) { Files.createDirectories(Path.of(base)); return Files.createTempDirectory(Path.of(base), "video-" + id + "-"); }
            return Files.createTempDirectory("video-" + id + "-");
        } catch (java.io.IOException e) {
            throw VideoFailure.transientFailure("TMP_DIR", "cannot create the work directory: " + e.getMessage(), e);
        }
    }

    static void deleteTree(Path dir) {
        if (dir == null) return;
        try (Stream<Path> w = Files.walk(dir)) {
            w.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) { /* best effort */ } });
        } catch (Exception ignored) { /* already gone */ }
    }

    static String sha256(Path f) {
        try (InputStream in = Files.newInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw VideoFailure.transientFailure("HASH", "cannot hash the original", e);
        }
    }

    private static Map<String, Object> planSummary(Plan plan) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("strategy", plan.strategy().name());
        m.put("reason", plan.reason());
        m.put("toneMapHdr", plan.toneMapHdr());
        m.put("constantFps", plan.constantFps());
        m.put("singleRendition", plan.singleRendition());
        m.put("predictedBytes", plan.predictedBytes());
        List<Map<String, Object>> rs = new ArrayList<>();
        for (RungPlan r : plan.rungs()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("rung", r.rung()); x.put("size", r.width() + "x" + r.height()); x.put("fps", r.fps()); x.put("mode", r.mode().name());
            x.put("lane", r.lane().name()); x.put("preset", r.preset()); x.put("crf", r.crfStart()); x.put("ceilingKbps", r.ceilingKbps());
            rs.add(x);
        }
        m.put("rungs", rs);
        return m;
    }

    /** A coarse class for the data model only (no decision depends on it): from bits-per-pixel and frame rate. */
    static String contentClass(ProbeInfo p) {
        if (p.fps() >= 50) return "HIGH_MOTION";
        return p.bpp() < 0.04 ? "SCREEN" : p.bpp() > 0.2 ? "HIGH_MOTION" : "MIXED";
    }
}
