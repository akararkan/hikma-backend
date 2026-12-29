package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** BF3: WebVTT caption tracks referenced from the HLS master (EXT-X-MEDIA TYPE=SUBTITLES). */
class HlsCaptionsTest {

    static final String STORED = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-INDEPENDENT-SEGMENTS
            #EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=480x854,CODECS="avc1.64001F,mp4a.40.2"
            480/h264/playlist.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=720x1280,CODECS="avc1.64001F,mp4a.40.2"
            720/h264/playlist.m3u8
            """;

    static List<HlsMaster.SubtitleTrack> four() {
        return List.of(new HlsMaster.SubtitleTrack("ckb", "کوردی (سۆرانی)", "/api/v1/media/videos/x/hls/subs/ckb.m3u8"),
                new HlsMaster.SubtitleTrack("kmr", "Kurdî (Kurmancî)", "/api/v1/media/videos/x/hls/subs/kmr.m3u8"),
                new HlsMaster.SubtitleTrack("ar", "العربية", "/api/v1/media/videos/x/hls/subs/ar.m3u8"),
                new HlsMaster.SubtitleTrack("en", "English \"CC\"", "/api/v1/media/videos/x/hls/subs/en.m3u8"));
    }

    @Test @DisplayName("every variant references the subtitle group; one EXT-X-MEDIA per language; variant URIs made absolute")
    void masterWithSubtitles() {
        String out = HlsMaster.withSubtitles(STORED, four(), rel -> "https://cdn.test/videos/x/v1/hls/" + rel);
        List<String> lines = out.lines().toList();
        assertThat(lines.get(0)).isEqualTo("#EXTM3U");
        assertThat(lines.stream().filter(l -> l.startsWith("#EXT-X-MEDIA:TYPE=SUBTITLES"))).hasSize(4);
        assertThat(out).contains("LANGUAGE=\"ckb\"").contains("LANGUAGE=\"kmr\"").contains("LANGUAGE=\"ar\"").contains("LANGUAGE=\"en\"")
                .contains("NAME=\"English 'CC'\"");                        // a double quote can't live in a quoted-string
        List<String> inf = lines.stream().filter(l -> l.startsWith("#EXT-X-STREAM-INF:")).toList();
        assertThat(inf).hasSize(2).allSatisfy(l -> assertThat(l).endsWith(",SUBTITLES=\"subs\""));
        assertThat(lines).contains("https://cdn.test/videos/x/v1/hls/480/h264/playlist.m3u8", "https://cdn.test/videos/x/v1/hls/720/h264/playlist.m3u8");
        // EXT-X-MEDIA must come before the variants that reference its group
        assertThat(lines.indexOf(lines.stream().filter(l -> l.startsWith("#EXT-X-MEDIA")).findFirst().orElseThrow()))
                .isLessThan(lines.indexOf(inf.get(0)));
    }

    @Test @DisplayName("idempotent: re-applying replaces, never duplicates; no tracks → no SUBTITLES attribute at all")
    void idempotentAndEmpty() {
        String once = HlsMaster.withSubtitles(STORED, four(), r -> r);
        String twice = HlsMaster.withSubtitles(once, four(), r -> r);
        assertThat(twice).isEqualTo(once);
        String none = HlsMaster.withSubtitles(once, List.of(), r -> r);
        assertThat(none).doesNotContain("SUBTITLES");
        assertThat(none.lines().filter(l -> l.startsWith("#EXT-X-STREAM-INF"))).hasSize(2);
    }

    @Test @DisplayName("subtitle media playlist: VOD, one segment covering the video, ENDLIST")
    void subtitlePlaylist() {
        String p = HlsMaster.subtitlePlaylist("/api/v1/media/videos/x/hls/subs/en.vtt?t=1.a", 12_400L);
        assertThat(p).startsWith("#EXTM3U\n").contains("#EXT-X-TARGETDURATION:13").contains("#EXT-X-PLAYLIST-TYPE:VOD")
                .contains("#EXTINF:12.400,\n/api/v1/media/videos/x/hls/subs/en.vtt?t=1.a\n").endsWith("#EXT-X-ENDLIST\n");
    }

    // ── tokens and access ───────────────────────────────────────────────────────

    final UUID videoId = UUID.randomUUID(), owner = UUID.randomUUID();
    final VideoStore store = mock(VideoStore.class);
    final VideoExposureGate gate = mock(VideoExposureGate.class);

    private VideoHlsService service(Clock clock) {
        VideoProperties props = new VideoProperties();
        return new VideoHlsService(mock(NamedParameterJdbcTemplate.class), store, gate, mock(S3StorageService.class),
                mock(MediaCdnRewriter.class), props, "test-secret".getBytes(StandardCharsets.UTF_8), clock);
    }

    private VideoRow row() {
        return new VideoRow(videoId, videoId, owner, "POST", "POST_MEDIA", "UPLOAD", "originals/v", null, null, null, "video/mp4",
                10_000L, 720, 1280, "REENCODE", VideoModel.Status.READY, 1, "cfg", null, null, 0, 100, null, false, null, null,
                "videos/" + videoId + "/v1/hls/master.m3u8", 0, null, null, null);
    }

    @Test @DisplayName("tokens: bound to one video, expire, and can't be tampered with")
    void tokens() {
        Clock t0 = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC);
        VideoHlsService s = service(t0);
        String tok = s.token(videoId);
        assertThat(s.verify(videoId, tok)).isTrue();
        assertThat(s.verify(UUID.randomUUID(), tok)).isFalse();
        assertThat(s.verify(videoId, tok + "x")).isFalse();
        assertThat(s.verify(videoId, "9999999999." + tok.substring(tok.indexOf('.') + 1))).isFalse();   // forged expiry
        assertThat(s.verify(videoId, null)).isFalse();
        assertThat(s.verify(videoId, "garbage")).isFalse();
        VideoHlsService later = service(Clock.offset(t0, java.time.Duration.ofHours(7)));
        assertThat(later.verify(videoId, tok)).isFalse();                          // 6 h default lifetime
    }

    @Test @DisplayName("access: public video, owner, or a valid token — otherwise 404 that reveals nothing")
    void access() {
        VideoHlsService s = service(Clock.systemUTC());
        when(store.find(videoId)).thenReturn(Optional.of(row()));
        when(gate.isPublic(videoId)).thenReturn(false);
        assertThat(s.requirePlayable(videoId, owner, null)).isNotNull();
        assertThat(s.requirePlayable(videoId, null, s.token(videoId))).isNotNull();
        assertThatThrownBy(() -> s.requirePlayable(videoId, UUID.randomUUID(), null)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> s.requirePlayable(videoId, null, "1.bad")).isInstanceOf(ResourceNotFoundException.class);
        when(gate.isPublic(videoId)).thenReturn(true);
        assertThat(s.requirePlayable(videoId, null, null)).isNotNull();
        when(store.find(videoId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> s.requirePlayable(videoId, owner, null)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test @DisplayName("absolute(): relative variant paths resolve against the master's directory; absolute ones are kept")
    void absolute() {
        assertThat(VideoHlsService.absolute("/api/v1/media/videos/a/v1/hls/", "480/h264/playlist.m3u8"))
                .isEqualTo("/api/v1/media/videos/a/v1/hls/480/h264/playlist.m3u8");
        assertThat(VideoHlsService.absolute("x/", "https://cdn/p.m3u8")).isEqualTo("https://cdn/p.m3u8");
        assertThat(VideoHlsService.absolute("x/", "/abs/p.m3u8")).isEqualTo("/abs/p.m3u8");
    }

    // ── real ffmpeg: the rewritten master is a valid HLS document a demuxer reads WITH the subtitle track ─────────

    /**
     * ffprobe must see the subtitle rendition the rewritten master declares (with its language), next to the video; the
     * subtitle media playlist must decode to the cues. (ffmpeg's HLS demuxer recognises subtitle renditions in a master
     * but does not pull their packets while interleaving fMP4 video, so the cue check reads the subtitle playlist itself.)
     */
    @Test @DisplayName("real ffmpeg: CMAF ladder + rewritten master → ffprobe sees video and a WebVTT 'en' subtitle; the subtitle playlist decodes")
    void realFfmpeg(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(new File("/opt/homebrew/bin/ffmpeg").canExecute() || onPath("ffmpeg"), "ffmpeg not installed");
        String ffmpeg = new File("/opt/homebrew/bin/ffmpeg").canExecute() ? "/opt/homebrew/bin/ffmpeg" : "ffmpeg";
        String ffprobe = new File("/opt/homebrew/bin/ffprobe").canExecute() ? "/opt/homebrew/bin/ffprobe" : "ffprobe";
        Path rung = Files.createDirectories(dir.resolve("480/h264"));
        run(dir, ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=480x270:rate=25:duration=4",
                "-c:v", "libx264", "-preset", "veryfast", "-g", "50", "-hls_time", "2", "-hls_playlist_type", "vod",
                "-hls_segment_type", "fmp4", "-hls_segment_filename", rung.resolve("seg_%d.m4s").toString(),
                rung.resolve("playlist.m3u8").toString());
        // the stored master as our pipeline writes it (relative variant path)
        String stored = HlsMaster.build(List.of(new HlsMaster.Entry(270, "h264", 480, 270, 25, 600_000, 0, 500_000, false, "480/h264/playlist.m3u8")));
        Files.writeString(dir.resolve("en.vtt"), "WEBVTT\n\n00:00:00.500 --> 00:00:03.000\nHello Nibras\n");
        Files.writeString(dir.resolve("en.m3u8"), HlsMaster.subtitlePlaylist("en.vtt", 4_000L));
        String master = HlsMaster.withSubtitles(stored, List.of(new HlsMaster.SubtitleTrack("en", "English", "en.m3u8")), r -> r);
        Files.writeString(dir.resolve("master.m3u8"), master);

        String probe = run(dir, ffprobe, "-v", "error", "-protocol_whitelist", "file", "-allowed_extensions", "ALL",
                "-show_entries", "stream=codec_type,codec_name:stream_tags=language", "-of", "csv=p=0", dir.resolve("master.m3u8").toString());
        assertThat(probe).contains("h264").contains("video").contains("webvtt").contains("subtitle");
        assertThat(probe.lines().filter(l -> l.contains("webvtt"))).anySatisfy(l -> assertThat(l).contains("en"));

        Path out = dir.resolve("extracted.vtt");
        run(dir, ffmpeg, "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file",
                "-i", dir.resolve("en.m3u8").toString(), "-c:s", "webvtt", out.toString());
        assertThat(Files.readString(out)).contains("Hello Nibras");
    }

    private static boolean onPath(String exe) {
        for (String p : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) if (new File(p, exe).canExecute()) return true;
        return false;
    }

    private static String run(Path dir, String... cmd) throws Exception {
        List<String> c = new ArrayList<>(List.of(cmd));
        Process p = new ProcessBuilder(c).directory(dir.toFile()).redirectErrorStream(true).start();
        String outText = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as(outText).isZero();
        return outText;
    }
}
