package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The exact command lines: security flags, GOP, metadata stripping, filter chains (spec §5.2, §8, §13). */
class FfmpegArgsTest {

    private static final FfmpegArgs.Caps CAPS = new FfmpegArgs.Caps(true, true, true, false, true, true, 8);
    private static final FfmpegArgs.Caps CAPS_ZIMG = new FfmpegArgs.Caps(true, true, true, true, true, true, 8);
    private final VideoProperties cfg = VideoProperties.defaults();

    private Plan plan(ProbeInfo p) { return VideoPlanner.plan(p, "post", null, p.sizeBytes(), cfg); }

    private static boolean has(List<String> c, String a, String b) {
        for (int i = 0; i + 1 < c.size(); i++) if (c.get(i).equals(a) && c.get(i + 1).equals(b)) return true;
        return false;
    }

    @Test @DisplayName("#16 every command opens its input with the protocol AND format whitelists")
    void inputsAreWhitelisted() {
        ProbeInfo p = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan pl = plan(p);
        RungPlan r = pl.top();
        Path src = Path.of("/tmp/in.bin"), out = Path.of("/tmp/out.mp4");
        List<List<String>> all = List.of(
                FfmpegArgs.probe("ffprobe", src),
                FfmpegArgs.keyframes("ffprobe", src),
                FfmpegArgs.encodeH264("ffmpeg", src, out, p, pl, r, CAPS, 20, 1.0, "slow", null, null, true),
                FfmpegArgs.encodeH264("ffmpeg", src, out, p, pl, r, CAPS, 20, 1.0, "slow", 4.0, 6.0, false),
                FfmpegArgs.encodeAv1("ffmpeg", src, out, p, pl, r, CAPS, 30, 6, true),
                FfmpegArgs.remux("ffmpeg", src, out, p, r),
                FfmpegArgs.scan("ffmpeg", src),
                FfmpegArgs.posterFrame("ffmpeg", src, out, 1.0, 1280),
                FfmpegArgs.vmaf("ffmpeg", out, src, p, pl, r, CAPS, null, null, "v.json", 4, 1));
        for (List<String> c : all) {
            assertThat(has(c, "-protocol_whitelist", "file,pipe")).as(c.toString()).isTrue();
            assertThat(c).doesNotContain("concat").doesNotContain("sh").doesNotContain("bash").doesNotContain("-c:sh");
        }
        for (List<String> c : all.subList(0, 8)) assertThat(has(c, "-format_whitelist", FfmpegArgs.FORMATS)).as(c.toString()).isTrue();
        assertThat(FfmpegArgs.FORMATS).doesNotContain("concat").doesNotContain("hls").doesNotContain("image2").doesNotContain("gif");
        // the input path is a single argument: a hostile file name can never become a second option
        assertThat(FfmpegArgs.remux("ffmpeg", Path.of("/tmp/a b; rm -rf x.mp4"), out, p, r)).contains("/tmp/a b; rm -rf x.mp4");
    }

    @Test @DisplayName("#22 outputs strip metadata, chapters, subtitles and data streams, and map only the first video/audio")
    void metadataStripped() {
        ProbeInfo p = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan pl = plan(p);
        for (List<String> c : List.of(
                FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 20, 1.0, "slow", null, null, true),
                FfmpegArgs.remux("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl.top()),
                FfmpegArgs.encodeAv1("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 30, 6, true))) {
            assertThat(has(c, "-map_metadata", "-1")).isTrue();
            assertThat(has(c, "-map_chapters", "-1")).isTrue();
            assertThat(c).contains("-sn", "-dn");
            assertThat(has(c, "-map", "0:v:0")).isTrue();
            assertThat(has(c, "-map", "0:a:0")).isTrue();
            assertThat(has(c, "-movflags", "+faststart")).isTrue();
            assertThat(has(c, "-fflags", "+bitexact")).isTrue();
        }
    }

    @Test @DisplayName("H.264: slow preset, capped CRF, High profile, level 4.1, yuv420p, closed 2 s GOP, no scenecut, BT.709 tags")
    void h264Settings() {
        ProbeInfo p = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan pl = plan(p);
        List<String> c = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 21, 1.0, "slow", null, null, true);
        assertThat(has(c, "-c:v", "libx264")).isTrue();
        assertThat(has(c, "-preset", "slow")).isTrue();
        assertThat(has(c, "-crf", "21")).isTrue();
        assertThat(has(c, "-profile:v", "high")).isTrue();
        assertThat(has(c, "-level:v", "4.1")).isTrue();
        assertThat(has(c, "-pix_fmt", "yuv420p")).isTrue();
        assertThat(has(c, "-g", "60")).isTrue();                 // 2 s × 30 fps
        assertThat(has(c, "-keyint_min", "60")).isTrue();
        assertThat(has(c, "-sc_threshold", "0")).isTrue();
        assertThat(has(c, "-force_key_frames", "expr:gte(t,n_forced*2)")).isTrue();
        assertThat(has(c, "-flags:v", "+cgop+bitexact")).isTrue();
        assertThat(has(c, "-color_primaries", "bt709") && has(c, "-color_trc", "bt709") && has(c, "-colorspace", "bt709")).isTrue();
        assertThat(c.get(c.indexOf("-maxrate") + 1)).endsWith("k");
        long maxrate = Long.parseLong(c.get(c.indexOf("-maxrate") + 1).replace("k", ""));
        assertThat(maxrate).isLessThanOrEqualTo(pl.top().ceilingKbps());
    }

    @Test @DisplayName("a lower CRF raises the bitrate ceiling (§5.3 step 5); 1080p60 uses level 4.2")
    void ceilingAndLevel() {
        ProbeInfo p = TestProbe.phone().fps(60).vbr(30_000_000L).size(28_000_000L).build();
        Plan pl = plan(p);
        List<String> base = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 20, 1.0, "slow", null, null, true);
        List<String> relaxed = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 17, 1.75, "slow", null, null, true);
        assertThat(Long.parseLong(relaxed.get(relaxed.indexOf("-maxrate") + 1).replace("k", "")))
                .isGreaterThan(Long.parseLong(base.get(base.indexOf("-maxrate") + 1).replace("k", "")));
        assertThat(has(base, "-level:v", "4.2")).isTrue();
        assertThat(has(base, "-g", "120")).isTrue();
    }

    @Test @DisplayName("sample chunks are cut with an accurate input seek and carry no audio")
    void sampleChunk() {
        ProbeInfo p = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan pl = plan(p);
        List<String> c = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, 20, 1.0, "medium", 12.5, 6.0, false);
        assertThat(c.indexOf("-ss")).isLessThan(c.indexOf("-i"));
        assertThat(has(c, "-ss", "12.5")).isTrue();
        assertThat(has(c, "-t", "6")).isTrue();
        assertThat(c).contains("-an").doesNotContain("0:a:0");
    }

    @Test @DisplayName("audio: copy when the plan says so, otherwise AAC at the planned bitrate and channel count")
    void audioArgs() {
        ProbeInfo copy = TestProbe.phone().audio("aac", 2, 192_000).vbr(10_000_000L).size(25_000_000L).build();
        Plan plc = plan(copy);
        List<String> c1 = FfmpegArgs.remux("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), copy, plc.top());
        assertThat(has(c1, "-c:v", "copy")).isTrue();
        assertThat(has(c1, "-c:a", "copy")).isTrue();
        ProbeInfo mp3 = TestProbe.phone().audio("mp3", 1, 128_000).vbr(10_000_000L).size(25_000_000L).build();
        Plan pla = plan(mp3);
        List<String> c2 = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), mp3, pla, pla.top(), CAPS, 20, 1.0, "slow", null, null, true);
        assertThat(has(c2, "-c:a", "aac")).isTrue();
        assertThat(has(c2, "-ac", "1")).isTrue();
        ProbeInfo silent = TestProbe.phone().noAudio().vbr(10_000_000L).size(25_000_000L).build();
        Plan pls = plan(silent);
        List<String> c3 = FfmpegArgs.encodeH264("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), silent, pls, pls.top(), CAPS, 20, 1.0, "slow", null, null, true);
        assertThat(c3).contains("-an").doesNotContain("0:a:0");
    }

    // ── filter chains ─────────────────────────────────────────────────────────

    @Test @DisplayName("filter chain: scale only when the size differs, always setsar=1 and yuv420p")
    void filterBasics() {
        ProbeInfo same = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan ps = plan(same);
        assertThat(FfmpegArgs.filterChain(same, ps, ps.top(), CAPS, false)).isEqualTo("setsar=1,format=yuv420p");
        RungPlan r480 = ps.rungs().stream().filter(r -> r.rung() == 480).findFirst().orElseThrow();
        String low = FfmpegArgs.filterChain(same, ps, r480, CAPS, false);
        assertThat(low).startsWith("scale=" + r480.width() + ":" + r480.height() + ":flags=lanczos");
        assertThat(FfmpegArgs.filterChain(same, ps, r480, CAPS, true)).contains("flags=bicubic");        // the VMAF reference kernel
    }

    @Test @DisplayName("VFR → fps= at the nominal rate; 120 fps → capped to 60; lower rung of 60 fps → 30")
    void fpsFilters() {
        ProbeInfo vfr = TestProbe.phone().vfr(true).fps(24).vbr(6_000_000L).build();
        Plan p1 = plan(vfr);
        assertThat(FfmpegArgs.filterChain(vfr, p1, p1.top(), CAPS, false)).contains("fps=24");
        ProbeInfo fast = TestProbe.phone().fps(120).vbr(20_000_000L).build();
        Plan p2 = plan(fast);
        assertThat(FfmpegArgs.filterChain(fast, p2, p2.top(), CAPS, false)).contains("fps=60");
        ProbeInfo sixty = TestProbe.phone().fps(60).vbr(20_000_000L).size(28_000_000L).build();
        Plan p3 = plan(sixty);
        RungPlan low = p3.rungs().stream().filter(r -> !r.top()).findFirst().orElseThrow();
        assertThat(FfmpegArgs.filterChain(sixty, p3, low, CAPS, false)).contains("fps=30");
        assertThat(FfmpegArgs.filterChain(sixty, p3, p3.top(), CAPS, false)).doesNotContain("fps=");
    }

    @Test @DisplayName("#13 HDR tone mapping: the zscale+hable chain when available, an HLG approximation otherwise, PQ needs zscale")
    void toneMapping() {
        ProbeInfo hlg = TestProbe.phone().codec("hevc", "Main 10", "yuv420p10le", 10).hdr("arib-std-b67").vbr(15_000_000L).build();
        Plan ph = plan(hlg);
        String withZ = FfmpegArgs.filterChain(hlg, ph, ph.top(), CAPS_ZIMG, false);
        assertThat(withZ).contains("zscale=t=linear").contains("tonemap=tonemap=hable").contains("zscale=t=bt709:m=bt709:r=tv").endsWith("format=yuv420p");
        String noZ = FfmpegArgs.filterChain(hlg, ph, ph.top(), CAPS, false);
        assertThat(noZ).contains("colorspace=all=bt709:iall=bt2020").doesNotContain("zscale");
        assertThat(FfmpegArgs.canToneMap(hlg, CAPS)).isTrue();
        ProbeInfo pq = TestProbe.phone().codec("hevc", "Main 10", "yuv420p10le", 10).hdr("smpte2084").vbr(15_000_000L).build();
        assertThat(FfmpegArgs.canToneMap(pq, CAPS)).isFalse();             // honest: no libzimg, no PQ
        assertThat(FfmpegArgs.canToneMap(pq, CAPS_ZIMG)).isTrue();
        assertThat(FfmpegArgs.canToneMap(TestProbe.phone().build(), CAPS)).isTrue();
    }

    @Test @DisplayName("HLS: fMP4 (CMAF), 2-second segments, relative names so a manifest never embeds a local path")
    void hls() {
        List<String> c = FfmpegArgs.hlsFmp4("ffmpeg", Path.of("/tmp/r720.mp4"), 2);
        assertThat(has(c, "-hls_segment_type", "fmp4")).isTrue();
        assertThat(has(c, "-hls_time", "2")).isTrue();
        assertThat(has(c, "-hls_playlist_type", "vod")).isTrue();
        assertThat(has(c, "-hls_segment_filename", "segment_%d.m4s")).isTrue();
        assertThat(c.get(c.size() - 1)).isEqualTo("playlist.m3u8");
    }

    @Test @DisplayName("VMAF: distorted first, reference through the same chain, JSON log, optional subsample")
    void vmafCommand() {
        ProbeInfo p = TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build();
        Plan pl = plan(p);
        List<String> c = FfmpegArgs.vmaf("ffmpeg", Path.of("/o.mp4"), Path.of("/i.mp4"), p, pl, pl.top(), CAPS, null, null, "v.json", 4, 3);
        String graph = c.get(c.indexOf("-filter_complex") + 1);
        assertThat(graph).contains("libvmaf=log_fmt=json:log_path=v.json:n_threads=4:n_subsample=3").contains("[d][r]");
        assertThat(c.indexOf("/o.mp4")).isLessThan(c.indexOf("/i.mp4"));
    }

    @Test @DisplayName("two-pass VBV for target-size mode")
    void twoPass() {
        ProbeInfo p = TestProbe.phone().duration(20).dims(1280, 720).vbr(6_000_000L).size(15_000_000L).build();
        Plan pl = VideoPlanner.plan(p, "chat", 10_000_000L, 15_000_000L, cfg);
        List<String> p1 = FfmpegArgs.twoPassFirst("ffmpeg", Path.of("/i"), p, pl, pl.top(), CAPS, Path.of("/w/pass"));
        List<String> p2 = FfmpegArgs.twoPassSecond("ffmpeg", Path.of("/i"), Path.of("/o.mp4"), p, pl, pl.top(), CAPS, Path.of("/w/pass"), 1.0);
        assertThat(has(p1, "-pass", "1")).isTrue();
        assertThat(has(p2, "-pass", "2")).isTrue();
        assertThat(has(p2, "-passlogfile", "/w/pass")).isTrue();
        assertThat(p2).contains("-b:v").contains("-maxrate").contains("-bufsize");
    }
}
