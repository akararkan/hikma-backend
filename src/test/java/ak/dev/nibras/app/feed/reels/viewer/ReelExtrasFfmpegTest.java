package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.media.video.FfmpegArgs;
import ak.dev.nibras.app.media.video.FfprobeParser;
import ak.dev.nibras.app.media.video.ProbeInfo;
import ak.dev.nibras.app.media.video.ProcessRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real ffmpeg on synthetic, neutral clips (lavfi test sources): the watermark really lands in the corner, metadata is
 * stripped, and the remix really is side by side with the chosen audio and the shorter duration. Skipped without ffmpeg.
 */
class ReelExtrasFfmpegTest {

    static String ffmpeg, ffprobe;

    @BeforeAll
    static void tools() {
        for (String d : List.of("/opt/homebrew/bin/", "/usr/local/bin/", "/usr/bin/")) {
            if (Files.isExecutable(Path.of(d + "ffmpeg")) && Files.isExecutable(Path.of(d + "ffprobe"))) {
                ffmpeg = d + "ffmpeg"; ffprobe = d + "ffprobe"; return;
            }
        }
    }

    static Path clip(Path dir, String name, String video, double seconds, boolean audio) {
        Assumptions.assumeTrue(ffmpeg != null, "ffmpeg not installed");
        Path out = dir.resolve(name);
        List<String> cmd = new java.util.ArrayList<>(List.of(ffmpeg, "-hide_banner", "-nostdin", "-y", "-loglevel", "error",
                "-f", "lavfi", "-i", video + ":d=" + seconds));
        if (audio) cmd.addAll(List.of("-f", "lavfi", "-i", "sine=frequency=440:d=" + seconds));
        cmd.addAll(List.of("-c:v", "libx264", "-pix_fmt", "yuv420p", "-preset", "ultrafast",
                "-metadata", "title=secret-title", "-metadata", "location=+33.3+44.4/"));
        if (audio) cmd.addAll(List.of("-c:a", "aac", "-shortest"));
        cmd.add(out.toString());
        ProcessRunner.Result r = ProcessRunner.run(cmd, dir, 60, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        return out;
    }

    static ProbeInfo probe(Path f) throws Exception {
        ProcessRunner.Result r = ProcessRunner.run(FfmpegArgs.probe(ffprobe, f), f.getParent(), 30, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        return FfprobeParser.parse(new ObjectMapper().readTree(r.output()), Files.size(f));
    }

    /** Mean luma of a w×h box at (x,y) of the first frame. */
    static double luma(Path video, int x, int y, int w, int h, Path dir) throws Exception {
        Path raw = dir.resolve("frame-" + System.nanoTime() + ".gray");
        ProcessRunner.Result r = ProcessRunner.run(List.of(ffmpeg, "-hide_banner", "-nostdin", "-y", "-loglevel", "error",
                "-i", video.toString(), "-frames:v", "1", "-vf", "crop=" + w + ":" + h + ":" + x + ":" + y + ",format=gray",
                "-f", "rawvideo", raw.toString()), dir, 30, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        byte[] px = Files.readAllBytes(raw);
        long sum = 0;
        for (byte b : px) sum += b & 0xff;
        return px.length == 0 ? 0 : (double) sum / px.length;
    }

    @Test
    void watermarkLandsBottomEndAndMetadataIsStripped(@TempDir Path dir) throws Exception {
        Path src = clip(dir, "black.mp4", "color=c=black:s=720x1280:r=30", 2, true);
        Path wm = Watermark.render("sara.k", 720, dir.resolve("wm.png"));
        Path out = dir.resolve("dl.mp4");
        ProcessRunner.Result r = ProcessRunner.run(ReelDownloadService.args(ffmpeg, src, wm, out, 20, true), dir, 120, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        ProbeInfo p = probe(out);
        assertThat(p.width()).isEqualTo(720);
        assertThat(p.height()).isEqualTo(1280);
        assertThat(p.vcodec()).isEqualTo("h264");
        assertThat(p.hasAudio()).isTrue();
        // the corner with the watermark is brighter than the untouched top-left corner of a black video
        double corner = luma(out, 720 - 24 - 120, 1280 - 48 - 30, 120, 24, dir);
        double untouched = luma(out, 0, 0, 120, 24, dir);
        assertThat(corner).isGreaterThan(untouched + 15);
        // no user/device metadata survives
        ProcessRunner.Result tags = ProcessRunner.run(List.of(ffprobe, "-v", "error", "-show_entries", "format_tags", "-of", "json",
                out.toString()), dir, 30, null);
        assertThat(tags.output()).doesNotContain("secret-title").doesNotContain("+33.3");
        assertThat(Files.size(out)).isLessThan(ReelDownloadService.MAX_BYTES);
    }

    @Test
    void remixIsSideBySideTrimmedToTheShorterClipWithMixedAudio(@TempDir Path dir) throws Exception {
        Path original = clip(dir, "orig.mp4", "testsrc2=s=720x1280:r=30", 3, true);
        Path mine = clip(dir, "mine.mp4", "testsrc=s=480x854:r=30", 2, true);
        Path out = dir.resolve("remix.mp4");
        ProcessRunner.Result r = ProcessRunner.run(ReelRemixService.args(ffmpeg, original, mine, out, 2.0, "BOTH", true, true, 23),
                dir, 180, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        ProbeInfo p = probe(out);
        assertThat(p.width()).isLessThanOrEqualTo(ReelRemixService.MAX_WIDTH);
        assertThat(p.width()).isGreaterThan(p.height());               // two portrait clips side by side → landscape
        assertThat(p.width() % 2).isZero();
        assertThat(p.hasAudio()).isTrue();
        assertThat(p.durationS()).isBetween(1.8, 2.2);
    }

    @Test
    void remixFallsBackToTheOriginalSoundWhenTheClipIsSilent(@TempDir Path dir) throws Exception {
        Path original = clip(dir, "orig.mp4", "testsrc2=s=720x1280:r=30", 2, true);
        Path silent = clip(dir, "silent.mp4", "testsrc=s=720x1280:r=30", 2, false);
        Path out = dir.resolve("remix.mp4");
        ProcessRunner.Result r = ProcessRunner.run(ReelRemixService.args(ffmpeg, original, silent, out, 2.0, "MINE", true, false, 23),
                dir, 180, null);
        assertThat(r.ok()).as(r.output()).isTrue();
        assertThat(probe(out).hasAudio()).isTrue();
    }
}
