package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Status;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Parsers and small pure helpers of the pipeline. */
class VideoParsersTest {

    private static final ObjectMapper M = new ObjectMapper();

    private static ProbeInfo probe(String json) throws Exception { return FfprobeParser.parse(M.readTree(json), 1234); }

    @Test @DisplayName("ffprobe: a phone H.264 + AAC file")
    void phoneFile() throws Exception {
        ProbeInfo p = probe("""
                {"streams":[
                  {"codec_type":"video","codec_name":"h264","profile":"High","width":1920,"height":1080,"pix_fmt":"yuv420p",
                   "r_frame_rate":"30/1","avg_frame_rate":"30/1","bit_rate":"8000000","nb_frames":"900","sample_aspect_ratio":"1:1",
                   "color_transfer":"bt709","disposition":{"attached_pic":0}},
                  {"codec_type":"audio","codec_name":"aac","profile":"LC","channels":2,"sample_rate":"48000","bit_rate":"128000"}],
                 "format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"30.000000","bit_rate":"8200000"}}
                """);
        assertThat(p.vcodec()).isEqualTo("h264");
        assertThat(p.orientedWidth()).isEqualTo(1920);
        assertThat(p.fps()).isEqualTo(30.0);
        assertThat(p.vfr()).isFalse();
        assertThat(p.hasAudio()).isTrue();
        assertThat(p.aBitrate()).isEqualTo(128000);
        assertThat(p.durationS()).isEqualTo(30.0);
        assertThat(p.hdr()).isFalse();
        assertThat(FfprobeParser.formatAccepted(p.formatName())).isTrue();
    }

    @Test @DisplayName("ffprobe: rotation from the display matrix swaps the oriented dimensions")
    void rotationSideData() throws Exception {
        ProbeInfo p = probe("""
                {"streams":[{"codec_type":"video","codec_name":"h264","profile":"High","width":1920,"height":1080,"pix_fmt":"yuv420p",
                  "r_frame_rate":"30/1","avg_frame_rate":"30/1","side_data_list":[{"side_data_type":"Display Matrix","rotation":-90}]}],
                 "format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"5"}}
                """);
        assertThat(p.rotation()).isEqualTo(270);
        assertThat(p.orientedWidth()).isEqualTo(1080);
        assertThat(p.orientedHeight()).isEqualTo(1920);
        assertThat(p.shortEdge()).isEqualTo(1080);
    }

    @Test @DisplayName("ffprobe: HLG / PQ are HDR; VFR is detected from avg vs nominal rate")
    void hdrAndVfr() throws Exception {
        ProbeInfo hlg = probe("""
                {"streams":[{"codec_type":"video","codec_name":"hevc","width":1920,"height":1080,"pix_fmt":"yuv420p10le",
                  "color_transfer":"arib-std-b67","color_primaries":"bt2020","r_frame_rate":"30/1","avg_frame_rate":"27/1"}],
                 "format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"5"}}
                """);
        assertThat(hlg.hdr()).isTrue();
        assertThat(hlg.bitDepth()).isEqualTo(10);
        assertThat(hlg.vfr()).isTrue();                // 27 vs 30 → > 2 % apart
    }

    @Test @DisplayName("ffprobe: an audio-only file has no video stream; cover art is not a video")
    void audioOnlyAndCoverArt() throws Exception {
        ProbeInfo a = probe("{\"streams\":[{\"codec_type\":\"audio\",\"codec_name\":\"mp3\",\"channels\":2}],\"format\":{\"format_name\":\"mp3\",\"duration\":\"3\"}}");
        assertThat(a.hasVideo()).isFalse();
        ProbeInfo cover = probe("""
                {"streams":[{"codec_type":"video","codec_name":"mjpeg","width":600,"height":600,"disposition":{"attached_pic":1}},
                            {"codec_type":"audio","codec_name":"aac","channels":2}],"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"200"}}
                """);
        assertThat(cover.hasVideo()).isFalse();
        assertThat(cover.attachedPicOnly()).isTrue();
    }

    @Test @DisplayName("only camera / editor containers are accepted; concat, hls, image sequences are not")
    void formatWhitelist() {
        assertThat(FfprobeParser.formatAccepted("mov,mp4,m4a,3gp,3g2,mj2")).isTrue();
        assertThat(FfprobeParser.formatAccepted("matroska,webm")).isTrue();
        assertThat(FfprobeParser.formatAccepted("avi")).isTrue();
        assertThat(FfprobeParser.formatAccepted("concat")).isFalse();
        assertThat(FfprobeParser.formatAccepted("hls,applehttp")).isFalse();
        assertThat(FfprobeParser.formatAccepted("image2")).isFalse();
        assertThat(FfprobeParser.formatAccepted("gif")).isFalse();
        assertThat(FfprobeParser.formatAccepted("")).isFalse();
    }

    // ── VMAF log ──────────────────────────────────────────────────────────────

    @Test @DisplayName("VMAF: mean and the worst-1% guard from a libvmaf JSON log")
    void vmafLog() throws Exception {
        StringBuilder sb = new StringBuilder("{\"frames\":[");
        for (int i = 0; i < 200; i++) {
            if (i > 0) sb.append(',');
            double v = i < 2 ? 60.0 : 98.0;                        // two awful frames out of 200 (= 1 %)
            sb.append("{\"frameNum\":").append(i).append(",\"metrics\":{\"vmaf\":").append(v).append("}}");
        }
        sb.append("]}");
        VmafLog.Score s = VmafLog.parse(M.readTree(sb.toString()));
        assertThat(s.frames()).isEqualTo(200);
        assertThat(s.mean()).isCloseTo(97.62, org.assertj.core.data.Offset.offset(0.01));
        assertThat(s.min()).isEqualTo(60.0);
        assertThat(s.p1()).isEqualTo(60.0);                        // the 1st percentile sits inside the bad frames
    }

    @Test
    void vmafPoolAndFallback() throws Exception {
        VmafLog.Score pooled = VmafLog.pool(List.of(new double[]{90, 100}, new double[]{95}));
        assertThat(pooled.frames()).isEqualTo(3);
        assertThat(pooled.mean()).isEqualTo(95.0);
        VmafLog.Score pooledOnly = VmafLog.parse(M.readTree("{\"pooled_metrics\":{\"vmaf\":{\"mean\":96.5,\"min\":88}}}"));
        assertThat(pooledOnly.mean()).isEqualTo(96.5);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> VmafLog.parse(M.readTree("{}")));
    }

    // ── sample chunks ─────────────────────────────────────────────────────────

    @Test @DisplayName("sample chunks: a short video is sampled whole")
    void shortIsWhole() {
        List<SamplePicker.Sample> s = SamplePicker.pick(10, 3, 6, new double[0], new double[0], new double[0]);
        assertThat(s).hasSize(1);
        assertThat(s.get(0).start()).isZero();
        assertThat(s.get(0).length()).isEqualTo(10.0);
    }

    @Test @DisplayName("sample chunks: the highest-motion and the darkest windows are included, no overlaps, time-ordered")
    void picksHardestWindows() {
        double[] t = new double[120], motion = new double[120], luma = new double[120];
        for (int i = 0; i < 120; i++) { t[i] = i * 0.5; motion[i] = 1; luma[i] = 120; }           // 60 s at 2 fps scan
        for (int i = 80; i < 96; i++) motion[i] = 30;                                             // a busy stretch at 40–48 s
        for (int i = 20; i < 36; i++) luma[i] = 12;                                               // a dark stretch at 10–18 s
        List<SamplePicker.Sample> s = SamplePicker.pick(60, 3, 6, t, motion, luma);
        assertThat(s).hasSize(3);
        assertThat(s.stream().anyMatch(x -> x.start() >= 36 && x.start() <= 48)).isTrue();
        assertThat(s.stream().anyMatch(x -> x.start() >= 6 && x.start() <= 18)).isTrue();
        for (int i = 1; i < s.size(); i++) assertThat(s.get(i).start()).isGreaterThanOrEqualTo(s.get(i - 1).start() + s.get(i - 1).length() - 1e-6);
    }

    @Test
    void scanOutputParsing() {
        String out = """
                frame:0    pts:0       pts_time:0
                lavfi.signalstats.YAVG=120.5
                lavfi.signalstats.YDIF=0.0
                frame:1    pts:15360   pts_time:0.5
                lavfi.signalstats.YAVG=118.0
                lavfi.signalstats.YDIF=7.25
                """;
        double[][] r = SamplePicker.parseScan(out);
        assertThat(r[0]).containsExactly(0.0, 0.5);
        assertThat(r[1]).containsExactly(0.0, 7.25);
        assertThat(r[2]).containsExactly(120.5, 118.0);
    }

    // ── HLS master ────────────────────────────────────────────────────────────

    @Test @DisplayName("HLS master: starts on the lowest rung, lists AV1 after H.264, carries RESOLUTION and CODECS")
    void masterPlaylist() {
        String m = HlsMaster.build(List.of(
                new HlsMaster.Entry(720, "h264", 1280, 720, 30, 2_500_000, 128_000, 2_000_000, true, "720/h264/playlist.m3u8"),
                new HlsMaster.Entry(240, "h264", 426, 240, 30, 400_000, 64_000, 350_000, true, "240/h264/playlist.m3u8"),
                new HlsMaster.Entry(720, "av1", 1280, 720, 30, 1_500_000, 128_000, 1_200_000, true, "720/av1/playlist.m3u8")));
        List<String> uris = m.lines().filter(l -> l.endsWith(".m3u8")).toList();
        assertThat(uris).containsExactly("240/h264/playlist.m3u8", "720/h264/playlist.m3u8", "720/av1/playlist.m3u8");
        assertThat(m).startsWith("#EXTM3U").contains("RESOLUTION=1280x720").contains("avc1.").contains("av01.").contains("mp4a.40.2")
                .contains("#EXT-X-INDEPENDENT-SEGMENTS");
        String silent = HlsMaster.build(List.of(new HlsMaster.Entry(360, "h264", 640, 360, 30, 800_000, 0, 0, false, "360/h264/playlist.m3u8")));
        assertThat(silent).doesNotContain("mp4a");
    }

    // ── poster ────────────────────────────────────────────────────────────────

    @Test @DisplayName("poster: a black frame loses to a textured one; a sharp frame beats a flat one")
    void posterScoring() {
        BufferedImage black = fill(0, 0, 0);
        BufferedImage flat = fill(128, 128, 128);
        BufferedImage sharp = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 200; y++) for (int x = 0; x < 200; x++) sharp.setRGB(x, y, ((x / 4 + y / 4) % 2 == 0) ? 0xE0E0E0 : 0x303030);
        double bl = PosterPicker.score(black).value(24), fl = PosterPicker.score(flat).value(24), sh = PosterPicker.score(sharp).value(24);
        assertThat(bl).isLessThan(fl);
        assertThat(fl).isLessThan(sh);
        assertThat(PosterPicker.score(black).meanLuma()).isLessThan(24);
    }

    private static BufferedImage fill(int r, int g, int b) {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) img.setRGB(x, y, (r << 16) | (g << 8) | b);
        return img;
    }

    // ── keys, state machine ───────────────────────────────────────────────────

    @Test @DisplayName("keys: private originals, versioned immutable derived files, the proxy can map a key back to its video")
    void keys() {
        UUID id = UUID.fromString("11111111-2222-3333-4444-555555555555");
        ZonedDateTime when = ZonedDateTime.of(2026, 3, 9, 1, 2, 3, 0, ZoneOffset.UTC);
        assertThat(VideoKeys.original(id, "abc", "MOV", when)).isEqualTo("originals/2026/03/" + id + "/abc.mov");
        assertThat(VideoKeys.mp4(id, 2, 720, "h264")).isEqualTo("videos/" + id + "/v2/mp4/720.mp4");
        assertThat(VideoKeys.mp4(id, 2, 720, "av1")).isEqualTo("videos/" + id + "/v2/mp4/720_av1.mp4");
        assertThat(VideoKeys.hlsMaster(id, 1)).isEqualTo("videos/" + id + "/v1/hls/master.m3u8");
        assertThat(VideoKeys.hlsDir(id, 1, 480, "copy")).isEqualTo("videos/" + id + "/v1/hls/480/h264/");
        assertThat(VideoKeys.isPrivate(VideoKeys.original(id, "x", "mp4", when))).isTrue();
        assertThat(VideoKeys.isPrivate("raw/" + id)).isTrue();
        assertThat(VideoKeys.isPrivate(VideoKeys.mp4(id, 1, 480, "h264"))).isFalse();
        assertThat(VideoKeys.videoIdOfKey("videos/" + id + "/v1/hls/master.m3u8")).isEqualTo(id);
        assertThat(VideoKeys.videoIdOfKey("media/" + id + "/poster.jpg")).isNull();
        assertThat(VideoKeys.videoIdOfKey("videos/not-a-uuid/x")).isNull();
        assertThat(VideoKeys.original(id, "abc", "../../etc", when)).doesNotContain("..");
    }

    @Test @DisplayName("state machine §10.2: legal moves, REJECTED is terminal, PARTIAL → READY | FAILED")
    void stateMachine() {
        assertThat(Status.UPLOADED.canMoveTo(Status.VALIDATING)).isTrue();
        assertThat(Status.VALIDATING.canMoveTo(Status.PLANNING)).isTrue();
        assertThat(Status.PLANNING.canMoveTo(Status.PROCESSING)).isTrue();
        assertThat(Status.PROCESSING.canMoveTo(Status.PARTIAL)).isTrue();
        assertThat(Status.PROCESSING.canMoveTo(Status.READY)).isTrue();
        assertThat(Status.PARTIAL.canMoveTo(Status.READY)).isTrue();
        assertThat(Status.PARTIAL.canMoveTo(Status.FAILED)).isTrue();
        assertThat(Status.PENDING_UPLOAD.canMoveTo(Status.REJECTED)).isTrue();
        for (Status s : Status.values()) if (s != Status.REJECTED) assertThat(Status.REJECTED.canMoveTo(s)).isFalse();
        assertThat(Status.READY.canMoveTo(Status.VALIDATING)).isFalse();
        assertThat(Status.PARTIAL.playableState()).isTrue();
        assertThat(Status.PROCESSING.playableState()).isFalse();
        assertThat(Status.REJECTED.terminal()).isTrue();
    }

    @Test
    void ladderKeyMapping() {
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.ladderKey("540p")).isEqualTo("v540");
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.ladderKey("240p")).isEqualTo("v240");
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.ladderKey("poster")).isNull();
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.ladderKey("hls")).isNull();
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.bestVideoUrl(java.util.Map.of("v540", "u540", "v240", "u240"))).isEqualTo("u540");
        assertThat(ak.dev.nibras.app.media.dto.MediaVariants.bestVideoUrl(java.util.Map.of("v720", "u720", "v540", "u540"))).isEqualTo("u720");
    }

    @Test @DisplayName("orphan sweeper: only old video-* directories under the configured tmp dir are removed")
    void orphanSweeper() throws Exception {
        java.nio.file.Path base = java.nio.file.Files.createTempDirectory("sweep-");
        VideoProperties p = VideoProperties.defaults();
        p.getWorker().setTmpDir(base.toString());
        java.nio.file.Path old = java.nio.file.Files.createDirectory(base.resolve("video-old"));
        java.nio.file.Path fresh = java.nio.file.Files.createDirectory(base.resolve("video-fresh"));
        java.nio.file.Path other = java.nio.file.Files.createDirectory(base.resolve("not-ours"));
        java.nio.file.Files.writeString(old.resolve("x.mp4"), "x");
        java.nio.file.Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 10_000_000L));
        java.nio.file.Files.setLastModifiedTime(other, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 10_000_000L));
        VideoSweeper sweeper = new VideoSweeper(null, null, p);
        assertThat(sweeper.sweepTmp()).isEqualTo(1);
        assertThat(java.nio.file.Files.exists(old)).isFalse();
        assertThat(java.nio.file.Files.exists(fresh)).isTrue();      // a live job's directory
        assertThat(java.nio.file.Files.exists(other)).isTrue();      // not ours
        VideoJobProcessor.deleteTree(base);
        VideoProperties none = VideoProperties.defaults();
        assertThat(new VideoSweeper(null, null, none).sweepTmp()).isZero();   // no configured dir: never scans the system tmp
    }
}
