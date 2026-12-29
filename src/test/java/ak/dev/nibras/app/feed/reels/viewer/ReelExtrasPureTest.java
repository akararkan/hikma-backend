package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.media.video.RenditionRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The v2 extras' pure decisions: Data saver rung, watermark text/size, ffmpeg argument arrays, collection names. */
class ReelExtrasPureTest {

    static RenditionRow row(int rung, String codec, String packaging, String key) {
        return new RenditionRow(UUID.randomUUID(), 1, rung, codec, packaging, rung * 9 / 16, rung, 30.0, 1_000_000L * rung / 480,
                128_000L, false, 1000, "CAPPED_CRF", 20.0, "slow", "vmaf", 95.0, 85.0, false, false, key, 1000L);
    }

    @Test
    void dataSaverPicksTheHighestRungAtOrBelow480() {
        var r = ReelRenditions.build(List.of(
                row(1080, "h264", "hls_cmaf", "k/1080/playlist.m3u8"), row(720, "h264", "hls_cmaf", "k/720/playlist.m3u8"),
                row(480, "h264", "hls_cmaf", "k/480/playlist.m3u8"), row(360, "h264", "hls_cmaf", "k/360/playlist.m3u8"),
                row(1080, "h264", "mp4", "k/mp4/1080.mp4"), row(1080, "av1", "hls_cmaf", "k/1080/av1/playlist.m3u8")),
                null, k -> "https://cdn/" + k);
        assertThat(r.dataSaverUrl()).isEqualTo("https://cdn/k/480/playlist.m3u8");
        assertThat(r.renditions()).extracting(ReelViewerDtos.Rendition::rung).containsExactly(360, 480, 720, 1080);
        assertThat(r.renditions().get(3).mp4Url()).isEqualTo("https://cdn/k/mp4/1080.mp4");
        assertThat(r.renditions().get(3).hlsUrl()).isEqualTo("https://cdn/k/1080/playlist.m3u8");   // never the AV1 one
    }

    @Test
    void dataSaverFallsBackToTheLowestWhenEveryRungIsAbove480() {
        var r = ReelRenditions.build(List.of(row(1080, "h264", "hls_cmaf", "a"), row(720, "h264", "hls_cmaf", "b")), null, k -> "u/" + k);
        assertThat(r.dataSaverUrl()).isEqualTo("u/b");
    }

    @Test
    void legacyLadderIsUsedWhenTheNewPipelineHasNothing() {
        var r = ReelRenditions.build(List.of(), Map.of("v720", "https://x/720.mp4", "v360", "https://x/360.mp4", "feed", "ignored"), k -> k);
        assertThat(r.renditions()).extracting(ReelViewerDtos.Rendition::rung).containsExactly(360, 720);
        assertThat(r.dataSaverUrl()).isEqualTo("https://x/360.mp4");
        assertThat(ReelRenditions.build(null, null, k -> k)).isEqualTo(ReelRenditions.Result.EMPTY);
    }

    @Test
    void watermarkTextUsesOnlyTheHandleAlphabet(@TempDir Path dir) throws Exception {
        assertThat(Watermark.text("sara.k")).isEqualTo("@sara.k · Nibras");
        assertThat(Watermark.text("sa‮ra<script>")).isEqualTo("@sarascript · Nibras");
        assertThat(Watermark.text(null)).isEqualTo("Nibras");
        Path png = Watermark.render("sara.k", 1080, dir.resolve("wm.png"));
        BufferedImage img = ImageIO.read(png.toFile());
        assertThat(img.getWidth() % 2).isZero();
        assertThat(img.getHeight() % 2).isZero();
        assertThat(img.getWidth()).isBetween(150, 1080);
        assertThat(img.getColorModel().hasAlpha()).isTrue();
    }

    @Test
    void downloadArgumentsAreAWhitelistedArrayThatStripsMetadata() {
        List<String> a = ReelDownloadService.args("ffmpeg", Path.of("/w/s.mp4"), Path.of("/w/wm.png"), Path.of("/w/o.mp4"), 20, true);
        assertThat(a).containsSequence("-protocol_whitelist", "file,pipe");
        assertThat(String.join(" ", a)).contains("overlay=W-w-24:H-h-48").contains("-map_metadata -1").contains("+faststart")
                .contains("0:a:0?");
        assertThat(ReelDownloadService.args("ffmpeg", Path.of("s"), Path.of("w"), Path.of("o"), 20, false)).doesNotContain("0:a:0?");
    }

    @Test
    void remixAudioModesPickTheRightTrackAndFallBackWhenOneIsSilent() {
        Path a = Path.of("a.mp4"), b = Path.of("b.mp4"), o = Path.of("o.mp4");
        String both = String.join(" ", ReelRemixService.args("ffmpeg", a, b, o, 10, "BOTH", true, true, 21));
        assertThat(both).contains("amix=inputs=2").contains("-map [aout]").contains("hstack=inputs=2").contains("-t 10.000");
        assertThat(String.join(" ", ReelRemixService.args("ffmpeg", a, b, o, 10, "ORIGINAL", true, true, 21))).contains("-map 0:a:0").doesNotContain("amix");
        assertThat(String.join(" ", ReelRemixService.args("ffmpeg", a, b, o, 10, "MINE", true, true, 21))).contains("-map 1:a:0");
        assertThat(String.join(" ", ReelRemixService.args("ffmpeg", a, b, o, 10, "MINE", true, false, 21))).contains("-map 0:a:0");
        assertThat(String.join(" ", ReelRemixService.args("ffmpeg", a, b, o, 10, "BOTH", false, true, 21))).contains("-map 1:a:0");
        assertThat(ReelRemixService.args("ffmpeg", a, b, o, 10, "BOTH", false, false, 21)).doesNotContain("-c:a");
    }

    @Test
    void collectionNamesAreSanitizedAndBounded() {
        assertThat(SaveCollectionService.normalize(null)).isNull();
        assertThat(SaveCollectionService.normalize("   ")).isNull();
        assertThat(SaveCollectionService.normalize("  Recipes  ")).isEqualTo("Recipes");
        assertThat(SaveCollectionService.normalize("مێژوو‮")).isEqualTo("مێژوو");
        assertThat(SaveCollectionService.normalize("x".repeat(200))).hasSize(64);
        assertThatThrownBy(() -> SaveCollectionService.normalize("​⁦")).isInstanceOf(ReelViewerException.class);
    }

    @Test
    void mediaSourcePrefersTheHighestH264Mp4AtOrBelow1080() {
        var k = ReelMediaSource.pickNew(List.of(row(1440, "h264", "mp4", "too-big"), row(1080, "av1", "mp4", "av1"),
                row(720, "h264", "mp4", "the-720"), row(1080, "h264", "hls_cmaf", "playlist")));
        assertThat(k).contains("the-720");
        assertThat(ReelMediaSource.pickNew(List.of())).isEmpty();
    }
}
