package ak.dev.nibras.app.moderation.safety;

import ak.dev.nibras.app.media.service.FfmpegRunner;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Extracts exactly the chosen frames with ffmpeg (spec §7.3). Commands are <b>argument arrays</b> (no shell) with a
 * protocol whitelist of {@code file} only, so a hostile container cannot make ffmpeg read other files or fetch URLs.
 * Frames are private temp JPEGs: {@link FrameSet#close()} deletes the whole directory, and callers hold it in a
 * try-with-resources — extracted frames are never persisted.
 */
@Slf4j
@Component
public class FrameExtractor {

    private static final Pattern PTS = Pattern.compile("pts_time:([0-9]+(?:\\.[0-9]+)?)");

    private final FfmpegRunner ffmpeg;

    public FrameExtractor(FfmpegRunner ffmpeg) { this.ffmpeg = ffmpeg; }

    public record Frame(long tMs, Path file) {
        public byte[] read() throws IOException { return Files.readAllBytes(file); }
    }

    /** Temp directory of extracted frames; deletes itself on close. */
    public static final class FrameSet implements AutoCloseable {
        private final Path dir;
        private final List<Frame> frames;
        FrameSet(Path dir, List<Frame> frames) { this.dir = dir; this.frames = List.copyOf(frames); }
        public List<Frame> frames() { return frames; }
        public Path dir() { return dir; }
        @Override public void close() {
            try (Stream<Path> s = Files.walk(dir)) {
                s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException ignored) { } });
            } catch (IOException ignored) { /* already gone */ }
        }
    }

    /** Duration in ms, or -1 when the file cannot be probed. */
    public long durationMs(Path video, int timeoutSec) {
        String out = ffmpeg.runForOutput(List.of(ffmpeg.ffprobeBin(), "-v", "error", "-protocol_whitelist", "file",
                "-show_entries", "format=duration", "-of", "csv=p=0", video.toString()), timeoutSec);
        if (out == null) return -1;
        try { return Math.round(Double.parseDouble(out.trim().split("\\s+")[0]) * 1000); } catch (RuntimeException e) { return -1; }
    }

    public FrameSet extract(Path video, List<Long> timestampsMs, Path parentDir, int maxDim, int timeoutSec) throws IOException {
        Path dir = Files.createTempDirectory(parentDir, "frames-");
        List<Frame> frames = new ArrayList<>();
        try {
            int i = 0;
            for (Long t : timestampsMs) {
                Path out = dir.resolve("f%03d.jpg".formatted(i++));
                List<String> cmd = List.of(ffmpeg.ffmpegBin(), "-hide_banner", "-loglevel", "error", "-protocol_whitelist", "file",
                        "-ss", String.format(Locale.ROOT, "%.3f", t / 1000.0), "-i", video.toString(),
                        "-frames:v", "1", "-an", "-sn", "-dn",
                        "-vf", "scale=w='min(%d,iw)':h=-2".formatted(maxDim), "-q:v", "3", "-y", out.toString());
                FfmpegRunner.RunResult r = ffmpeg.run(cmd, timeoutSec);
                if (r.ok() && Files.exists(out) && Files.size(out) > 0) frames.add(new Frame(t, out));
                else log.debug("[SAFETY] no frame at {}ms ({})", t, r.timedOut() ? "timeout" : "ffmpeg exit " + r.exitCode());
            }
        } catch (RuntimeException | IOException e) {
            new FrameSet(dir, frames).close();
            throw e;
        }
        return new FrameSet(dir, frames);
    }

    /** Timestamps (ms) of scene changes, cheap single pass. Empty on any problem. */
    public List<Long> sceneChanges(Path video, double threshold, int timeoutSec) {
        FfmpegRunner.RunResult r = ffmpeg.run(List.of(ffmpeg.ffmpegBin(), "-hide_banner", "-protocol_whitelist", "file", "-i", video.toString(),
                "-an", "-sn", "-dn", "-vf", "select='gt(scene,%s)',showinfo".formatted(threshold), "-f", "null", "-"), timeoutSec);
        List<Long> out = new ArrayList<>();
        if (r.timedOut()) return out;
        Matcher m = PTS.matcher(r.output());
        while (m.find() && out.size() < 200) out.add(Math.round(Double.parseDouble(m.group(1)) * 1000));
        return out;
    }
}
