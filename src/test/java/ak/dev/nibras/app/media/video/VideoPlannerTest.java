package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The quality-first planner (spec §4, §6, §7, §8): decisions only — nothing here touches ffmpeg. */
class VideoPlannerTest {

    private final VideoProperties cfg = VideoProperties.defaults();

    private Plan plan(TestProbe p) { return VideoPlanner.plan(p.build(), "post", null, p.size, cfg); }

    private static List<Integer> rungIds(Plan pl) { return pl.rungs().stream().map(RungPlan::rung).toList(); }

    @Test @DisplayName("#7 an inefficient 25 MB H.264 phone video gets a quality-gated re-encode")
    void inefficientSourceIsReencoded() {
        // 25 MB / 30 s = 6.7 Mbps at 1080p30 → 0.107 bpp (> the 0.09 budget)
        Plan pl = plan(TestProbe.phone().size(25_000_000L).vbr(6_700_000L));
        assertThat(pl.strategy()).isEqualTo(Strategy.QUALITY_REENCODE);
        RungPlan top = pl.top();
        assertThat(top.rung()).isEqualTo(1080);
        assertThat(top.mode()).isEqualTo(RateMode.CAPPED_CRF);
        assertThat(top.crfStart()).isEqualTo(20);
        assertThat(top.crfMin()).isEqualTo(16);
        assertThat(top.crfMax()).isEqualTo(23);
        assertThat(top.preset()).isEqualTo("slow");
    }

    @Test @DisplayName("#8 an already efficient, compatible source is remuxed — no quality loss")
    void efficientSourceIsRemuxed() {
        // 3.0 Mbps at 1080p30 = 0.048 bpp, comfortably under budget
        Plan pl = plan(TestProbe.phone().size(12_000_000L).vbr(3_000_000L));
        assertThat(pl.strategy()).isEqualTo(Strategy.REMUX);
        assertThat(pl.top().mode()).isEqualTo(RateMode.REMUX);
        assertThat(pl.top().lane()).isEqualTo(Lane.FAST);            // instant: playable at once
        assertThat(pl.reason()).contains("efficient");
    }

    @Test @DisplayName("a tiny file is simply remuxed")
    void tinyIsRemuxed() {
        Plan pl = plan(TestProbe.phone().size(2_000_000L).vbr(14_000_000L).duration(1.1));
        assertThat(pl.strategy()).isEqualTo(Strategy.REMUX);
        assertThat(pl.singleRendition()).isTrue();
    }

    @Test @DisplayName("#9 1080p60: the top rung keeps 1080 and 60 fps, lower rungs may use 30 fps")
    void sixtyFps() {
        Plan pl = plan(TestProbe.phone().fps(60).vbr(20_000_000L).size(28_000_000L));
        assertThat(pl.top().rung()).isEqualTo(1080);
        assertThat(pl.top().fps()).isEqualTo(60.0);
        assertThat(pl.rungs().stream().filter(r -> !r.top())).allSatisfy(r -> assertThat(r.fps()).isEqualTo(30.0));
        assertThat(pl.rungs().stream().filter(r -> !r.top()).count()).isGreaterThan(0);
    }

    @Test @DisplayName("above 60 fps is capped at 60 (and that is a transcode: the rate changes)")
    void over60Capped() {
        Plan pl = plan(TestProbe.phone().fps(120).vbr(20_000_000L));
        assertThat(pl.top().fps()).isEqualTo(60.0);
        assertThat(pl.strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(pl.constantFps()).isTrue();
    }

    @Test @DisplayName("#10 a 720p source: no upscale, no 1080 rung, top rung is 720")
    void noUpscale() {
        Plan pl = plan(TestProbe.phone().dims(1280, 720).vbr(5_000_000L).size(20_000_000L));
        assertThat(rungIds(pl)).doesNotContain(1080).contains(720);
        assertThat(pl.top().rung()).isEqualTo(720);
        assertThat(pl.top().width()).isEqualTo(1280);
        for (RungPlan r : pl.rungs()) assertThat(r.rung()).isLessThanOrEqualTo(720);
    }

    @Test @DisplayName("a 4K source is scaled down to the 1080 cap, with even dimensions")
    void fourKCapped() {
        Plan pl = plan(TestProbe.phone().dims(3840, 2160).vbr(40_000_000L).size(28_000_000L).duration(10));
        assertThat(pl.top().rung()).isEqualTo(1080);
        assertThat(pl.top().width()).isEqualTo(1920);
        assertThat(pl.top().height()).isEqualTo(1080);
        assertThat(pl.strategy()).isNotEqualTo(Strategy.REMUX);       // scaling needs an encode
    }

    @Test @DisplayName("#15 a vertical phone video with rotation metadata: oriented, even dimensions, transcode")
    void rotation() {
        // stored 1920x1080 with a 90° display matrix = displayed 1080x1920
        Plan pl = plan(TestProbe.phone().dims(1920, 1080).rotation(90).vbr(9_000_000L).size(25_000_000L));
        assertThat(pl.applyRotation()).isTrue();
        assertThat(pl.strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(pl.top().width()).isEqualTo(1080);
        assertThat(pl.top().height()).isEqualTo(1920);
        assertThat(pl.top().rung()).isEqualTo(1080);                   // short edge
        for (RungPlan r : pl.rungs()) { assertThat(r.width() % 2).isZero(); assertThat(r.height() % 2).isZero(); }
    }

    @Test @DisplayName("the ladder's rungs keep the aspect ratio and every dimension is even")
    void ladderDimensions() {
        Plan pl = plan(TestProbe.phone().dims(1080, 1920).vbr(10_000_000L).size(25_000_000L));
        assertThat(rungIds(pl)).containsExactly(1080, 720, 480, 360, 240);
        for (RungPlan r : pl.rungs()) {
            assertThat(r.width() % 2).isZero();
            assertThat(r.height() % 2).isZero();
            assertThat((double) r.height() / r.width()).isCloseTo(1920.0 / 1080.0, org.assertj.core.data.Offset.offset(0.02));
        }
    }

    @Test @DisplayName("#13 HDR is tone-mapped to SDR and forces a compatibility transcode")
    void hdr() {
        Plan pl = plan(TestProbe.phone().codec("hevc", "Main 10", "yuv420p10le", 10).hdr("arib-std-b67").vbr(15_000_000L));
        assertThat(pl.strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(pl.toneMapHdr()).isTrue();
    }

    @Test @DisplayName("HEVC / 10-bit / odd pixel formats are not remuxed")
    void incompatibleCodecs() {
        assertThat(plan(TestProbe.phone().codec("hevc", "Main", "yuv420p", 8)).strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(plan(TestProbe.phone().codec("h264", "High 4:2:2", "yuv422p", 8)).strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(plan(TestProbe.phone().codec("vp9", "Profile 0", "yuv420p", 8)).strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
        assertThat(plan(TestProbe.phone().codec("prores", "HQ", "yuv422p10le", 10)).strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
    }

    @Test @DisplayName("variable frame rate → constant at the NOMINAL rate (never retimed to 30)")
    void vfr() {
        Plan pl = plan(TestProbe.phone().vfr(true).fps(24).vbr(6_000_000L));
        assertThat(pl.constantFps()).isTrue();
        assertThat(pl.top().fps()).isEqualTo(24.0);
        assertThat(pl.strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
    }

    @Test @DisplayName("non-square pixels are converted")
    void nonSquarePixels() {
        Plan pl = plan(TestProbe.phone().dims(1440, 1080).sar(4, 3).vbr(8_000_000L));
        assertThat(pl.fixPixelAspect()).isTrue();
        assertThat(pl.top().width()).isEqualTo(1920);
        assertThat(pl.strategy()).isEqualTo(Strategy.COMPAT_TRANSCODE);
    }

    @Test @DisplayName("never a rung bitrate above the source's; the start sits at or below the ceiling")
    void neverAboveSourceBitrate() {
        Plan pl = plan(TestProbe.phone().vbr(2_000_000L).size(25_000_000L).fps(30).duration(100));
        for (RungPlan r : pl.rungs()) {
            assertThat(r.ceilingKbps()).isLessThanOrEqualTo(2000L);
            assertThat(r.startKbps()).isLessThanOrEqualTo(r.ceilingKbps());
        }
    }

    @Test @DisplayName("bits-per-pixel budget: start = 0.09 × w × h × fps, never below the source's ceiling rule")
    void bppMath() {
        ProbeInfo p = TestProbe.phone().vbr(30_000_000L).size(28_000_000L).duration(8).build();
        assertThat(p.bpp()).isCloseTo(30_000_000.0 / (1920.0 * 1080 * 30), org.assertj.core.data.Offset.offset(1e-9));
        Plan pl = VideoPlanner.plan(p, "post", null, 28_000_000L, cfg);
        long expected = Math.round(0.09 * 1920 * 1080 * 30 / 1000.0);          // 5599 kbps
        assertThat(pl.top().startKbps()).isEqualTo(Math.min(expected, 8000L));
        assertThat(pl.top().ceilingKbps()).isLessThanOrEqualTo(8000L);
    }

    @Test @DisplayName("a very short clip is a single rendition, no ladder")
    void shortClip() {
        Plan pl = plan(TestProbe.phone().duration(2.0).vbr(12_000_000L).size(3_500_000L));
        assertThat(pl.singleRendition()).isTrue();
        assertThat(pl.rungs()).hasSize(1);
    }

    @Test @DisplayName("chat is a single rendition by use case")
    void chatSingle() {
        Plan pl = VideoPlanner.plan(TestProbe.phone().vbr(10_000_000L).size(25_000_000L).build(), "chat", null, 25_000_000L, cfg);
        assertThat(pl.rungs()).hasSize(1);
        assertThat(pl.top().lane()).isEqualTo(Lane.FAST);
    }

    @Test @DisplayName("lanes: first playable rung is 480 (medium preset); top is slow in the enhance lane")
    void lanes() {
        Plan pl = plan(TestProbe.phone().vbr(10_000_000L).size(25_000_000L));
        RungPlan r480 = pl.rungs().stream().filter(r -> r.rung() == 480).findFirst().orElseThrow();
        assertThat(r480.lane()).isEqualTo(Lane.FAST);
        assertThat(r480.preset()).isEqualTo("medium");
        assertThat(pl.top().lane()).isEqualTo(Lane.ENHANCE);
        assertThat(pl.top().preset()).isEqualTo("slow");
        assertThat(pl.rungs().stream().filter(r -> r.lane() == Lane.FAST)).hasSize(1);
    }

    @Test @DisplayName("a 360p source: the source rung is the fast rung and there is no ladder")
    void lowResSource() {
        Plan pl = plan(TestProbe.phone().dims(640, 360).vbr(2_000_000L).size(8_000_000L));
        assertThat(pl.rungs()).hasSize(1);
        assertThat(pl.top().rung()).isEqualTo(360);
        assertThat(pl.top().lane()).isEqualTo(Lane.FAST);
    }

    // ── audio ─────────────────────────────────────────────────────────────────

    @Test @DisplayName("#11 AAC at 128 kbps or higher is copied, never re-encoded")
    void audioCopy() {
        assertThat(plan(TestProbe.phone().audio("aac", 2, 128_000)).top().audioCopy()).isTrue();
        assertThat(plan(TestProbe.phone().audio("aac", 2, 256_000)).top().audioCopy()).isTrue();
        assertThat(plan(TestProbe.phone().audio("aac", 2, 96_000)).top().audioCopy()).isFalse();
        assertThat(plan(TestProbe.phone().audio("mp3", 2, 192_000)).top().audioCopy()).isFalse();
        assertThat(plan(TestProbe.phone().audio("opus", 2, 128_000)).top().audioCopy()).isFalse();
        assertThat(plan(TestProbe.phone().audio("aac", 6, 384_000)).top().audioCopy()).isFalse();          // 5.1 → stereo AAC
    }

    @Test @DisplayName("mono voice gets the lower mono bitrate; a silent video has no audio at all")
    void audioBitrates() {
        RungPlan mono = plan(TestProbe.phone().audio("mp3", 1, 64_000).vbr(10_000_000L).size(25_000_000L)).top();
        assertThat(mono.mono()).isTrue();
        assertThat(mono.audioKbps()).isLessThanOrEqualTo(96);
        RungPlan silent = plan(TestProbe.phone().noAudio().vbr(10_000_000L).size(25_000_000L)).top();
        assertThat(silent.audioKbps()).isZero();
        assertThat(silent.audioCopy()).isFalse();
    }

    // ── target-size mode (§7) ─────────────────────────────────────────────────

    @Test @DisplayName("target size: bitrate = (target × 8 × 0.95 − audio × duration) / duration")
    void targetSizeMath() {
        ProbeInfo p = TestProbe.phone().duration(20).dims(1280, 720).vbr(6_000_000L).size(15_000_000L).build();
        Plan pl = VideoPlanner.plan(p, "chat", 10_000_000L, 15_000_000L, cfg);
        assertThat(pl.strategy()).isEqualTo(Strategy.TARGET_SIZE);
        assertThat(pl.unreachable()).isFalse();
        RungPlan r = pl.top();
        assertThat(r.mode()).isEqualTo(RateMode.TWO_PASS);
        double expectedKbps = (10_000_000L * 8 * 0.95 - r.audioKbps() * 1000.0 * 20) / 20 / 1000.0;
        assertThat((double) r.startKbps()).isCloseTo(expectedKbps, org.assertj.core.data.Offset.offset(2.0));
    }

    @Test @DisplayName("target size: steps down a rung when the top would fall below the quality floor")
    void targetSizeStepsDown() {
        ProbeInfo p = TestProbe.phone().duration(60).vbr(8_000_000L).size(60_000_000L).build();
        // 4 MB for 60 s of 1080p30 is ≈ 0.4 Mbps — far below 0.05 bpp at 1080p; a lower rung fits
        Plan pl = VideoPlanner.plan(p, "chat", 4_000_000L, 60_000_000L, cfg);
        assertThat(pl.unreachable()).isFalse();
        assertThat(pl.top().rung()).isLessThan(1080);
        double bpp = pl.top().startKbps() * 1000.0 / ((double) pl.top().width() * pl.top().height() * pl.top().fps());
        assertThat(bpp).isGreaterThanOrEqualTo(cfg.getSizePolicy().getBppFloor());
    }

    @Test @DisplayName("target size: TARGET_UNREACHABLE with the smallest quality-preserving size — never a silent degrade")
    void targetUnreachable() {
        ProbeInfo p = TestProbe.phone().duration(120).vbr(8_000_000L).size(120_000_000L).build();
        Plan pl = VideoPlanner.plan(p, "chat", 500_000L, 120_000_000L, cfg);
        assertThat(pl.unreachable()).isTrue();
        assertThat(pl.smallestQualityBytes()).isGreaterThan(500_000L);
    }

    @Test @DisplayName("the plan never contains a rung above the source's short edge")
    void noRungAboveSource() {
        for (int[] d : new int[][]{{1920, 1080}, {1280, 720}, {854, 480}, {640, 360}, {426, 240}, {1080, 1920}, {720, 1280}, {2560, 1440}, {3840, 2160}}) {
            Plan pl = plan(TestProbe.phone().dims(d[0], d[1]).vbr(8_000_000L).size(25_000_000L));
            int shortEdge = Math.min(d[0], d[1]);
            for (RungPlan r : pl.rungs()) assertThat(r.rung()).isLessThanOrEqualTo(Math.max(240, Math.min(shortEdge, 1080)));
            assertThat(pl.top().rung()).isEqualTo(Math.min(shortEdge, 1080));
        }
    }
}
