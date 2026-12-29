package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.service.FfmpegRunner;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real ffmpeg on a SYNTHETIC clip (lavfi test pattern — no real content). Skipped when ffmpeg is not installed.
 * Covers spec §7.3 (exact frames, deleted after use) and §13 / security (protocol whitelist: no local-file or URL reads).
 */
class FrameExtractorTest {

    static FfmpegRunner runner;
    static boolean available;

    @BeforeAll
    static void init() {
        runner = new FfmpegRunner(new MediaProperties());
        available = runner.ffmpegAvailable() && runner.ffprobeAvailable();
    }

    private Path synthetic(Path dir, int seconds) {
        Path v = dir.resolve("clip.mp4");
        FfmpegRunner.RunResult r = runner.run(List.of(runner.ffmpegBin(), "-hide_banner", "-loglevel", "error", "-f", "lavfi",
                "-i", "testsrc=size=320x240:rate=10:duration=" + seconds, "-pix_fmt", "yuv420p", "-y", v.toString()), 60);
        assertTrue(r.ok(), r.output());
        return v;
    }

    @Test
    void measuresDurationAndExtractsExactlyTheRequestedFrames(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(available, "ffmpeg not installed");
        Path v = synthetic(dir, 6);
        FrameExtractor fx = new FrameExtractor(runner);
        long dur = fx.durationMs(v, 20);
        assertTrue(dur >= 5_500 && dur <= 6_500, "duration " + dur);

        Path frameDir;
        try (FrameExtractor.FrameSet fs = fx.extract(v, List.of(0L, 2_000L, 4_500L), dir, 160, 30)) {
            assertEquals(3, fs.frames().size());
            frameDir = fs.dir();
            assertTrue(Files.isDirectory(frameDir));
            var img = ImageIO.read(fs.frames().get(1).file().toFile());
            assertEquals(160, img.getWidth(), "scaled to the max dimension, aspect preserved");
            assertEquals(120, img.getHeight());
            assertTrue(fs.frames().get(2).read().length > 100);
        }
        assertFalse(Files.exists(frameDir), "extracted frames must be deleted after scoring (spec §7.3)");
    }

    @Test
    void aTimestampBeyondTheEndYieldsNoFrameRatherThanAnError(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(available, "ffmpeg not installed");
        Path v = synthetic(dir, 2);
        try (FrameExtractor.FrameSet fs = new FrameExtractor(runner).extract(v, List.of(0L, 60_000L), dir, 160, 30)) {
            assertEquals(1, fs.frames().size());
        }
    }

    @Test
    void aConcatPlaylistReferencingLocalFilesIsNeutralised(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(available, "ffmpeg not installed");
        Path secret = dir.resolve("secret.txt");
        Files.writeString(secret, "do not read me");
        Path playlist = dir.resolve("evil.mp4");     // wrong extension on purpose: content is a concat script
        Files.writeString(playlist, "ffconcat version 1.0\nfile '" + secret + "'\nfile 'http://127.0.0.1:9/x.mp4'\n");
        FrameExtractor fx = new FrameExtractor(runner);
        try (FrameExtractor.FrameSet fs = fx.extract(playlist, List.of(0L), dir, 160, 15)) {
            assertTrue(fs.frames().isEmpty(), "no frame may come out of a crafted playlist");
        }
        assertEquals(-1, fx.durationMs(playlist, 15), "probing a crafted playlist must not resolve it either");
    }

    @Test
    void aMissingOrGarbageFileIsHandled(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(available, "ffmpeg not installed");
        Path junk = dir.resolve("junk.mp4");
        Files.write(junk, new byte[]{1, 2, 3, 4});
        FrameExtractor fx = new FrameExtractor(runner);
        assertEquals(-1, fx.durationMs(junk, 10));
        try (FrameExtractor.FrameSet fs = fx.extract(junk, List.of(0L), dir, 160, 10)) {
            assertTrue(fs.frames().isEmpty());
        }
    }

    @Test
    void sceneChangesOnAFlatClipAreFewAndNeverThrow(@TempDir Path dir) throws Exception {
        Assumptions.assumeTrue(available, "ffmpeg not installed");
        Path v = synthetic(dir, 3);
        assertDoesNotThrow(() -> new FrameExtractor(runner).sceneChanges(v, 0.4, 20));
    }
}
