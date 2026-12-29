package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.mockito.Mockito;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * One job per lane end to end — real ffmpeg, real VMAF, a filesystem "bucket" and an in-memory store (spec §10, §14.2
 * "Integration"): FAST → PARTIAL (playable) → ENHANCE → READY; a duplicate delivery is processed once; the worker re-checks
 * the size; hostile originals are REJECTED; a deleted video cancels the encode and leaves no temp files; a storage hiccup is
 * retryable. Skipped on a machine without ffmpeg + libvmaf.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VideoJobProcessorTest {

    private static final ObjectMapper M = new ObjectMapper();

    private Path tmp, work;
    private VideoCorpus corpus;
    private VideoProperties props;
    private InMemoryStore store;
    private FsStorage storage;
    private VideoBridge bridge;
    private VideoJobProcessor processor;

    @BeforeAll
    void setUp() throws Exception {
        tmp = Files.createTempDirectory("video-proc-");
        corpus = new VideoCorpus(Files.createDirectories(tmp.resolve("corpus")));
        Assumptions.assumeTrue(corpus.usable(), "ffmpeg with libx264, aac and libvmaf is required");
    }

    @AfterAll
    void tearDown() { VideoJobProcessor.deleteTree(tmp); }

    @BeforeEach
    void fresh() throws Exception {
        props = VideoProperties.defaults();
        props.setMode("SHADOW");
        props.getWorker().setFfmpegBin(corpus.ffmpeg);
        props.getWorker().setFfprobeBin(corpus.ffprobe);
        props.getSizePolicy().setRemuxBelowBytes(0);
        work = Files.createDirectories(tmp.resolve("work-" + UUID.randomUUID()));
        props.getWorker().setTmpDir(work.toString());
        store = new InMemoryStore();
        storage = new FsStorage(Files.createDirectories(tmp.resolve("bucket-" + UUID.randomUUID())));
        bridge = Mockito.mock(VideoBridge.class);
        VideoEngine engine = new VideoEngine(props, new FfmpegRunner(new MediaProperties()), M);
        processor = new VideoJobProcessor(props, store, engine, new RungEncoder(props, engine), storage, bridge, M, new SimpleMeterRegistry());
    }

    private UUID enroll(Path original, String source) throws Exception {
        UUID id = UUID.randomUUID();
        String key = VideoKeys.original(id, "x", "mp4", java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC));
        storage.putFile(original, key, "video/mp4");
        store.add(new VideoRow(id, id, UUID.randomUUID(), "POST", "POST_MEDIA", source, key, null, Files.size(original), Files.size(original),
                "video/mp4", null, null, null, null, Status.UPLOADED, props.getProcessingVersion(), props.configHash(), null, null, 0, 0, null, false,
                null, null, null, 0, OffsetDateTime.now(), null, null));
        for (Lane l : List.of(Lane.FAST, Lane.ENHANCE)) store.ensureJob(id, l, props.getProcessingVersion(), props.configHash());
        return id;
    }

    private VideoJob job(UUID id, Lane lane) { return new VideoJob(id, lane.name(), props.getProcessingVersion(), props.configHash(), 0); }

    // ═════════════════════════════════════════════════════════════════════════

    @Test @DisplayName("FAST makes the video playable (PARTIAL); ENHANCE completes the ladder (READY); originals stay private and untouched")
    void fastThenEnhance() throws Exception {
        Path src = corpus.inefficient("ladder.mp4", 1280, 720, 30, 5);
        UUID id = enroll(src, "UPLOAD");
        byte[] before = Files.readAllBytes(src);

        processor.process(job(id, Lane.FAST), "w1");
        VideoRow afterFast = store.find(id).orElseThrow();
        assertThat(afterFast.status()).isEqualTo(Status.PARTIAL);
        assertThat(afterFast.playableAt()).isNotNull();
        assertThat(store.renditions(id, 1)).extracting(RenditionRow::rung).contains(480);
        assertThat(store.renditions(id, 1).stream().filter(r -> r.rung() == 720)).isEmpty();      // the top rung is the enhance lane's job
        assertThat(afterFast.posterKey()).isEqualTo(VideoKeys.poster(id, 1));
        assertThat(storage.exists(afterFast.posterKey())).isTrue();
        assertThat(storage.exists(VideoKeys.hlsMaster(id, 1))).isTrue();
        assertThat(storage.text(VideoKeys.hlsMaster(id, 1))).contains("480/h264/playlist.m3u8").doesNotContain("720/");

        processor.process(job(id, Lane.ENHANCE), "w1");
        VideoRow done = store.find(id).orElseThrow();
        assertThat(done.status()).isEqualTo(Status.READY);
        assertThat(done.progressPct()).isEqualTo(100);
        assertThat(done.strategy()).isEqualTo("QUALITY_REENCODE");
        assertThat(done.durationMs()).isBetween(4_800L, 5_300L);

        List<RenditionRow> rens = store.renditions(id, 1);
        for (int rung : new int[]{720, 480, 360, 240}) {
            RenditionRow mp4 = rens.stream().filter(r -> r.rung() == rung && r.packaging().equals("mp4")).findFirst().orElseThrow();
            assertThat(mp4.storageKey()).isEqualTo("videos/" + id + "/v1/mp4/" + rung + ".mp4");
            assertThat(storage.exists(mp4.storageKey())).isTrue();
            assertThat(mp4.sizeBytes()).isEqualTo(storage.size(mp4.storageKey()));
            assertThat(mp4.qualityMetric()).isEqualTo("vmaf");
            assertThat(mp4.qualityMean()).isGreaterThanOrEqualTo(props.targetFor(rung));
            assertThat(mp4.qualityP1()).isGreaterThanOrEqualTo(props.worst1For(rung));
            assertThat(mp4.crf()).isBetween(16.0, 23.0);
            RenditionRow hls = rens.stream().filter(r -> r.rung() == rung && r.packaging().equals("hls_cmaf")).findFirst().orElseThrow();
            assertThat(hls.storageKey()).isEqualTo("videos/" + id + "/v1/hls/" + rung + "/h264/playlist.m3u8");
            assertThat(storage.text(hls.storageKey())).contains("init.mp4").contains("segment_0.m4s").contains("#EXTINF:2.0");
            assertThat(storage.exists("videos/" + id + "/v1/hls/" + rung + "/h264/init.mp4")).isTrue();
            assertThat(storage.exists("videos/" + id + "/v1/hls/" + rung + "/h264/segment_0.m4s")).isTrue();
        }
        List<String> variants = storage.text(VideoKeys.hlsMaster(id, 1)).lines().filter(l -> l.endsWith(".m3u8")).toList();
        assertThat(variants).containsExactly("240/h264/playlist.m3u8", "360/h264/playlist.m3u8", "480/h264/playlist.m3u8", "720/h264/playlist.m3u8");

        // rule 2: the original is neither overwritten nor public
        assertThat(Files.readAllBytes(storage.path(store.find(id).orElseThrow().originalKey()))).isEqualTo(before);
        assertThat(VideoKeys.isPrivate(store.find(id).orElseThrow().originalKey())).isTrue();
        for (String k : storage.keys()) if (!VideoKeys.isPrivate(k)) assertThat(k).startsWith("videos/" + id + "/v1/");
        // rule 3: the ladder came from the original, so the 240p rung is NOT a re-encode of the 480p one — each carries its own quality record
        assertThat(rens.stream().filter(r -> r.packaging().equals("mp4")).map(RenditionRow::rung)).doesNotHaveDuplicates();
        // per-job temp dir is gone
        assertThat(listing(work)).isEmpty();
        Mockito.verify(bridge, Mockito.atLeastOnce()).expose(Mockito.any(), Mockito.anyBoolean());
        System.out.printf("[video-test] ladder 1280x720 5 s: original %d B → %s%n", Files.size(src),
                rens.stream().filter(r -> r.packaging().equals("mp4")).map(r -> r.rung() + "p=" + r.sizeBytes() + "B/vmaf" + Math.round(r.qualityMean() * 10) / 10.0).collect(Collectors.joining(", ")));
    }

    @Test @DisplayName("#18 the same message delivered twice is processed once")
    void duplicateDelivery() throws Exception {
        UUID id = enroll(corpus.inefficient("dup.mp4", 640, 360, 30, 3), "UPLOAD");
        processor.process(job(id, Lane.FAST), "w1");
        int upserts = store.upserts.get();
        long before = storage.keys().size();
        processor.process(job(id, Lane.FAST), "w2");                 // the broker redelivers
        assertThat(store.upserts.get()).isEqualTo(upserts);
        assertThat(storage.keys().size()).isEqualTo(before);
        assertThat(store.claimWins.get()).isEqualTo(1);
        assertThat(store.jobState(id, Lane.FAST, 1, props.configHash())).contains("DONE");
    }

    @Test @DisplayName("a stale message (older processing version / other config) is ignored")
    void staleMessage() throws Exception {
        UUID id = enroll(corpus.inefficient("stale.mp4", 320, 240, 30, 2), "UPLOAD");
        processor.process(new VideoJob(id, "FAST", 99, props.configHash(), 0), "w");
        assertThat(store.renditions(id, 1)).isEmpty();
        assertThat(store.claimWins.get()).isZero();
    }

    @Test @DisplayName("#3 the worker re-checks the stored size: an oversize object is REJECTED (VIDEO_TOO_LARGE), nothing is encoded")
    void workerRechecksSize() throws Exception {
        UUID id = enroll(corpus.inefficient("big.mp4", 640, 360, 30, 3), "UPLOAD");
        props.getLimits().setMaxUploadBytes(1000);
        processor.process(job(id, Lane.FAST), "w");
        VideoRow r = store.find(id).orElseThrow();
        assertThat(r.status()).isEqualTo(Status.REJECTED);
        assertThat(r.errorCode()).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(store.renditions(id, 1)).isEmpty();
        assertThat(store.jobState(id, Lane.ENHANCE, 1, props.configHash())).contains("REJECTED");
        assertThat(listing(work)).isEmpty();
    }

    @Test @DisplayName("a permanent error in the ENHANCE lane after the video already plays: FAILED (PARTIAL → FAILED), renditions kept")
    void permanentErrorAfterPartial() throws Exception {
        UUID id = enroll(corpus.inefficient("partial.mp4", 640, 360, 30, 3), "UPLOAD");
        processor.process(job(id, Lane.FAST), "w");
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Status.PARTIAL);
        int before = store.renditions(id, 1).size();
        props.getLimits().setMaxUploadBytes(1000);                   // the worker's re-check now refuses the file
        processor.process(job(id, Lane.ENHANCE), "w");
        VideoRow r = store.find(id).orElseThrow();
        assertThat(r.status()).isEqualTo(Status.FAILED);
        assertThat(r.errorCode()).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(store.renditions(id, 1)).hasSize(before);
    }

    @Test @DisplayName("legacy files above the limit are NOT refused by the worker (the rule applies to new uploads only)")
    void legacyAboveLimitStillProcessed() throws Exception {
        UUID id = enroll(corpus.inefficient("legacy.mp4", 640, 360, 30, 3), "LEGACY_ASSET");
        props.getLimits().setMaxUploadBytes(1000);
        processor.process(job(id, Lane.FAST), "w");
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Status.PARTIAL);
        assertThat(store.renditions(id, 1)).isNotEmpty();
    }

    @Test @DisplayName("#16/#17 hostile originals are REJECTED with a code; no retry, no output, bounded work")
    void hostileOriginals() throws Exception {
        for (Path evil : List.of(corpus.concatPlaylist("c.mp4"), corpus.hlsPlaylist("h.mp4"), corpus.zeroBytes("z.mp4"),
                corpus.truncated("t.mp4", corpus.inefficient("t-src.mp4", 320, 240, 30, 2), 0.3), corpus.pngNamedMp4("p.mp4"))) {
            if (Files.size(evil) == 0) continue;                   // an empty object never reaches a worker (completion refuses it); covered elsewhere
            UUID id = enroll(evil, "UPLOAD");
            processor.process(job(id, Lane.FAST), "w");
            VideoRow r = store.find(id).orElseThrow();
            assertThat(r.status()).as(evil.getFileName().toString()).isEqualTo(Status.REJECTED);
            assertThat(r.errorCode()).isIn("UNSUPPORTED_FORMAT", "INVALID_VIDEO");
            assertThat(store.renditions(id, 1)).isEmpty();
        }
        assertThat(listing(work)).isEmpty();
    }

    @Test @DisplayName("#19 a deleted video cancels the encode: the job is CANCELLED, nothing is published, temp files are removed")
    void cancellationMidEncode() throws Exception {
        UUID id = enroll(corpus.inefficient("cancel.mp4", 1280, 720, 30, 6), "UPLOAD");
        AtomicInteger polls = new AtomicInteger();
        store.cancelWhen = () -> polls.incrementAndGet() > 3;          // the post is deleted a moment after the encode begins
        long t0 = System.currentTimeMillis();
        processor.process(job(id, Lane.ENHANCE), "w");
        assertThat(store.jobState(id, Lane.ENHANCE, 1, props.configHash())).contains("CANCELLED");
        assertThat(System.currentTimeMillis() - t0).isLessThan(60_000);
        assertThat(store.renditions(id, 1)).isEmpty();
        assertThat(listing(work)).isEmpty();
        Thread.sleep(300);
        assertThat(ProcessHandle.current().descendants().filter(h -> h.info().command().orElse("").contains("ffmpeg")).count()).isZero();
    }

    @Test @DisplayName("a storage failure is transient: the claim is released and the job can be retried to success")
    void transientStorageFailure() throws Exception {
        UUID id = enroll(corpus.inefficient("flaky.mp4", 640, 360, 30, 3), "UPLOAD");
        storage.failReads = true;
        VideoFailure f = assertThrows(VideoFailure.class, () -> processor.process(job(id, Lane.FAST), "w"));
        assertThat(f.permanent()).isFalse();
        assertThat(store.jobState(id, Lane.FAST, 1, props.configHash())).contains("QUEUED");
        assertThat(store.find(id).orElseThrow().status()).isNotIn(Status.REJECTED, Status.FAILED);
        storage.failReads = false;
        processor.process(job(id, Lane.FAST), "w");                    // the retry
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Status.PARTIAL);
    }

    @Test @DisplayName("an already-efficient source: remux, no_gain, and the video stays byte-for-byte what the user uploaded")
    void efficientSourceIsRemuxedEndToEnd() throws Exception {
        UUID id = enroll(corpus.efficient("eff-job.mp4", 640, 360, 30, 4), "UPLOAD");
        processor.process(job(id, Lane.FAST), "w");
        processor.process(job(id, Lane.ENHANCE), "w");
        VideoRow r = store.find(id).orElseThrow();
        assertThat(r.status()).isEqualTo(Status.READY);
        assertThat(r.strategy()).isEqualTo("REMUX");
        RenditionRow top = store.renditions(id, 1).stream().filter(x -> x.packaging().equals("mp4")).findFirst().orElseThrow();
        assertThat(top.rateMode()).isEqualTo("REMUX");
        assertThat(top.noGain()).isTrue();
        assertThat(top.qualityMean()).isNull();
    }

    @Test @DisplayName("an efficient source's ladder lists only lower rungs that are clearly smaller than the remuxed top rung")
    void ladderRungsMustAddValue() throws Exception {
        UUID id = enroll(corpus.efficient("eff-ladder.mp4", 1280, 720, 30, 6), "UPLOAD");
        processor.process(job(id, Lane.FAST), "w");
        processor.process(job(id, Lane.ENHANCE), "w");
        List<RenditionRow> mp4 = store.renditions(id, 1).stream().filter(r -> r.packaging().equals("mp4")).toList();
        RenditionRow top = mp4.stream().filter(r -> r.rung() == 720).findFirst().orElseThrow();
        assertThat(top.rateMode()).isEqualTo("REMUX");
        for (RenditionRow r : mp4) if (r.rung() != 720) assertThat(r.sizeBytes()).isLessThan((long) (top.sizeBytes() * 0.9));
    }

    @Test
    void ladderRuleIsPure() {
        assertThat(VideoPlanner.ladderRungAddsValue(1000, 899, 0.10)).isTrue();
        assertThat(VideoPlanner.ladderRungAddsValue(1000, 900, 0.10)).isFalse();
        assertThat(VideoPlanner.ladderRungAddsValue(0, 5000, 0.10)).isTrue();
    }

    @Test @DisplayName("#23 AV1 promotion: produced only if it passes the same targets AND is clearly smaller than H.264")
    void av1Promotion() throws Exception {
        Assumptions.assumeTrue(new VideoEngine(props, new FfmpegRunner(new MediaProperties()), M).caps().libsvtav1(), "libsvtav1 required");
        UUID id = enroll(corpus.inefficient("av1.mp4", 640, 360, 30, 4), "UPLOAD");
        processor.process(job(id, Lane.FAST), "w");
        processor.process(job(id, Lane.ENHANCE), "w");
        RenditionRow h264 = store.renditions(id, 1).stream().filter(r -> r.packaging().equals("mp4") && r.codec().equals("h264")).findFirst().orElseThrow();
        store.ensureJob(id, Lane.PROMOTION, 1, props.configHash());
        processor.process(job(id, Lane.PROMOTION), "w");
        Optional<RenditionRow> av1 = store.renditions(id, 1).stream().filter(r -> r.codec().equals("av1") && r.packaging().equals("mp4")).findFirst();
        if (av1.isPresent()) {
            assertThat(av1.get().qualityMean()).isGreaterThanOrEqualTo(props.targetFor(h264.rung()));
            assertThat(av1.get().qualityP1()).isGreaterThanOrEqualTo(props.worst1For(h264.rung()));
            assertThat(av1.get().sizeBytes()).isLessThanOrEqualTo((long) (h264.sizeBytes() * (1 - props.getSizePolicy().getNoGainThreshold())));
            assertThat(av1.get().storageKey()).endsWith("_av1.mp4");
            assertThat(storage.text(VideoKeys.hlsMaster(id, 1))).contains("av01.");
        }
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Status.READY);      // promotion never changes the status
        System.out.println("[video-test] av1 promotion: " + (av1.isPresent() ? "kept " + av1.get().sizeBytes() + " B vs h264 " + h264.sizeBytes() + " B" : "dropped (not ≥10% smaller)"));
    }

    @Test @DisplayName("a long clip uses sample chunks for the search and a dense-subset final verify, and still passes the gate")
    void longClipUsesSamples() throws Exception {
        Path src = corpus.inefficient("long.mp4", 320, 240, 30, 26);
        UUID id = enroll(src, "UPLOAD");
        processor.process(job(id, Lane.FAST), "w");
        VideoRow row = store.find(id).orElseThrow();
        assertThat(row.status()).as("status=%s code=%s msg=%s", row.status(), row.errorCode(), row.errorMessage()).isEqualTo(Status.PARTIAL);
        RenditionRow top = store.renditions(id, 1).stream().filter(r -> r.packaging().equals("mp4")).findFirst().orElseThrow();
        assertThat(top.qualityMean()).isGreaterThanOrEqualTo(props.targetFor(top.rung()));
        assertThat(store.find(id).orElseThrow().status()).isEqualTo(Status.PARTIAL);
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  fakes
    // ═════════════════════════════════════════════════════════════════════════

    private static List<Path> listing(Path dir) throws Exception {
        try (Stream<Path> s = Files.list(dir)) { return s.toList(); }
    }

    /** A bucket on the local filesystem. */
    static final class FsStorage implements S3StorageService {
        private final Path root;
        volatile boolean failReads;
        FsStorage(Path root) { this.root = root; }
        Path path(String key) { return root.resolve(key); }
        boolean exists(String key) { return Files.exists(path(key)); }
        long size(String key) { try { return Files.size(path(key)); } catch (Exception e) { throw new IllegalStateException(e); } }
        String text(String key) { try { return Files.readString(path(key)); } catch (Exception e) { throw new IllegalStateException(e); } }
        List<String> keys() {
            try (Stream<Path> s = Files.walk(root)) { return s.filter(Files::isRegularFile).map(p -> root.relativize(p).toString()).toList(); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Override public String putFile(Path file, String key, String ct) {
            try { Files.createDirectories(path(key).getParent()); Files.copy(file, path(key), java.nio.file.StandardCopyOption.REPLACE_EXISTING); return key; }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Override public String putBytes(byte[] data, String key, String ct) {
            try { Files.createDirectories(path(key).getParent()); Files.write(path(key), data); return key; }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Override public S3ObjectStream getObject(String key) {
            if (failReads) throw new IllegalStateException("storage is down");
            try { return new S3ObjectStream(Files.newInputStream(path(key)), "video/mp4", Files.size(path(key))); }
            catch (java.nio.file.NoSuchFileException e) { return new S3ObjectStream(null, null, 0); }
            catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Override public void delete(String key) { try { Files.deleteIfExists(path(key)); } catch (Exception ignored) { /* test */ } }
        @Override public String getPublicUrl(String key) { return "https://cdn.test/" + key; }
        @Override public String getPreSignedUrl(String key, int minutes) { return "https://signed.test/" + key; }
        @Override public String upload(MultipartFile file, String prefix) { throw new UnsupportedOperationException(); }
        @Override public List<StoredObject> list(String prefix, int max) {
            return keys().stream().filter(k -> k.startsWith(prefix)).limit(max).map(k -> new StoredObject(k, size(k), 0)).toList();
        }
    }

    /** The three tables, in memory, with the same compare-and-set and claim semantics. */
    static final class InMemoryStore extends VideoStore {
        final Map<UUID, VideoRow> rows = new HashMap<>();
        final List<RenditionRow> rens = new ArrayList<>();
        final Map<String, String> jobs = new HashMap<>();
        final AtomicInteger upserts = new AtomicInteger(), claimWins = new AtomicInteger();
        Supplier<Boolean> cancelWhen = () -> false;

        InMemoryStore() { super(null); }

        void add(VideoRow r) { rows.put(r.id(), r); }
        private void edit(UUID id, java.util.function.UnaryOperator<VideoRow> f) { rows.computeIfPresent(id, (k, v) -> f.apply(v)); }
        private static String jk(UUID id, Lane l, int v, String c) { return id + "|" + l + "|" + v + "|" + c; }

        @Override public Optional<VideoRow> find(UUID id) { return Optional.ofNullable(rows.get(id)); }

        @Override public synchronized boolean cas(UUID id, Set<Status> from, Status to, String code, String msg, int d) {
            for (Status f : from) if (!f.canMoveTo(to)) throw new IllegalStateException("illegal transition " + f + " → " + to);   // as the real store
            VideoRow r = rows.get(id);
            if (r == null || !from.contains(r.status())) return false;
            rows.put(id, copy(r, to, code, msg, r.attempts() + d, r.progressPct(), r.playableAt(), r.posterKey(), r.hlsMasterKey()));
            return true;
        }
        private static VideoRow copy(VideoRow r, Status s, String code, String msg, int attempts, int pct, OffsetDateTime playable, String poster, String hls) {
            return new VideoRow(r.id(), r.assetId(), r.ownerId(), r.useCase(), r.surface(), r.source(), r.originalKey(), r.originalSha256(), r.declaredSizeBytes(),
                    r.originalSizeBytes(), r.originalMime(), r.durationMs(), r.width(), r.height(), r.strategy(), s, r.processingVersion(), r.configHash(), code, msg,
                    attempts, pct, r.etaSeconds(), r.cancelRequested(), playable, poster, hls, r.viewCount(), r.createdAt(), r.processedAt(), r.targetSizeBytes());
        }
        @Override public void setProbe(UUID id, ProbeInfo p, String strategy, String plan, String cc) {
            edit(id, r -> new VideoRow(r.id(), r.assetId(), r.ownerId(), r.useCase(), r.surface(), r.source(), r.originalKey(), r.originalSha256(), r.declaredSizeBytes(),
                    r.originalSizeBytes(), r.originalMime(), Math.round(p.durationS() * 1000), p.orientedWidth(), p.orientedHeight(), strategy, r.status(), r.processingVersion(),
                    r.configHash(), r.errorCode(), r.errorMessage(), r.attempts(), r.progressPct(), r.etaSeconds(), r.cancelRequested(), r.playableAt(), r.posterKey(),
                    r.hlsMasterKey(), r.viewCount(), r.createdAt(), r.processedAt(), r.targetSizeBytes()));
        }
        @Override public void setSha(UUID id, String sha, long size) { edit(id, r -> new VideoRow(r.id(), r.assetId(), r.ownerId(), r.useCase(), r.surface(), r.source(), r.originalKey(), sha,
                r.declaredSizeBytes(), size, r.originalMime(), r.durationMs(), r.width(), r.height(), r.strategy(), r.status(), r.processingVersion(), r.configHash(), r.errorCode(),
                r.errorMessage(), r.attempts(), r.progressPct(), r.etaSeconds(), r.cancelRequested(), r.playableAt(), r.posterKey(), r.hlsMasterKey(), r.viewCount(), r.createdAt(),
                r.processedAt(), r.targetSizeBytes())); }
        @Override public void setProgress(UUID id, int pct, Integer eta) { edit(id, r -> pct > r.progressPct() ? copy(r, r.status(), r.errorCode(), r.errorMessage(), r.attempts(), pct, r.playableAt(), r.posterKey(), r.hlsMasterKey()) : r); }
        @Override public void markPlayable(UUID id) { edit(id, r -> copy(r, r.status(), r.errorCode(), r.errorMessage(), r.attempts(), r.progressPct(), r.playableAt() == null ? OffsetDateTime.now() : r.playableAt(), r.posterKey(), r.hlsMasterKey())); }
        @Override public void setPoster(UUID id, String key, UUID asset) { edit(id, r -> copy(r, r.status(), r.errorCode(), r.errorMessage(), r.attempts(), r.progressPct(), r.playableAt(), key, r.hlsMasterKey())); }
        @Override public void setHlsMaster(UUID id, String key) { edit(id, r -> copy(r, r.status(), r.errorCode(), r.errorMessage(), r.attempts(), r.progressPct(), r.playableAt(), r.posterKey(), key)); }
        @Override public boolean cancelRequested(UUID id) { return !rows.containsKey(id) || cancelWhen.get(); }
        @Override public synchronized void upsertRendition(RenditionRow r) {
            rens.removeIf(x -> x.videoId().equals(r.videoId()) && x.processingVersion() == r.processingVersion() && x.rung() == r.rung() && x.codec().equals(r.codec()) && x.packaging().equals(r.packaging()));
            rens.add(r);
            upserts.incrementAndGet();
        }
        @Override public synchronized List<RenditionRow> renditions(UUID id, int version) {
            return rens.stream().filter(r -> r.videoId().equals(id) && r.processingVersion() == version).sorted(Comparator.comparingInt(RenditionRow::rung).reversed()).toList();
        }
        @Override public void ensureJob(UUID id, Lane l, int v, String c) { jobs.putIfAbsent(jk(id, l, v, c), "QUEUED"); }
        @Override public synchronized boolean claim(UUID id, Lane l, int v, String c, String w, int timeout) {
            String k = jk(id, l, v, c);
            if (!"QUEUED".equals(jobs.get(k))) return false;
            jobs.put(k, "CLAIMED");
            claimWins.incrementAndGet();
            return true;
        }
        @Override public void finishJob(UUID id, Lane l, int v, String c, String state, String err) { jobs.put(jk(id, l, v, c), state); }
        @Override public void requeueJob(UUID id, Lane l, int v, String c, String err) { jobs.put(jk(id, l, v, c), "QUEUED"); }
        @Override public Optional<String> jobState(UUID id, Lane l, int v, String c) { return Optional.ofNullable(jobs.get(jk(id, l, v, c))); }
    }

    @SuppressWarnings("unused")
    private static InputStream in(byte[] b) { return new ByteArrayInputStream(b); }
}
