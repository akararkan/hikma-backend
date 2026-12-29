package ak.dev.nibras.app.media.video;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic, SAFE synthetic test corpus (spec §14.1), generated with ffmpeg's lavfi sources — no explicit, violent or
 * otherwise harmful imagery exists anywhere in the repository; every picture is a test pattern, noise or a gradient.
 * Files are small (≤ 1 MB) so the real-encoder tests stay fast.
 */
final class VideoCorpus {

    final String ffmpeg;
    final String ffprobe;
    final Path dir;

    VideoCorpus(Path dir) {
        this.dir = dir;
        this.ffmpeg = which("ffmpeg");
        this.ffprobe = which("ffprobe");
    }

    static String which(String bin) {
        for (String p : new String[]{"/opt/homebrew/bin/" + bin, "/usr/local/bin/" + bin, "/usr/bin/" + bin}) {
            if (Files.isExecutable(Path.of(p))) return p;
        }
        return null;
    }

    boolean usable() {
        if (ffmpeg == null || ffprobe == null) return false;
        String filters = out(List.of(ffmpeg, "-hide_banner", "-filters"));
        String enc = out(List.of(ffmpeg, "-hide_banner", "-encoders"));
        return filters.contains(" libvmaf ") && enc.contains("libx264") && enc.contains(" aac ");
    }

    // ── sources ───────────────────────────────────────────────────────────────

    /** Test pattern + sine, H.264 + AAC at a deliberately wasteful quality (an "inefficient phone video"). */
    Path inefficient(String name, int w, int h, double fps, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=" + fps + ":duration=" + seconds,
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=" + seconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "8", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-shortest"));
    }

    /** The same pattern squeezed hard: already efficient (low bits per pixel). */
    Path efficient(String name, int w, int h, double fps, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=" + fps + ":duration=" + seconds,
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=" + seconds,
                "-c:v", "libx264", "-preset", "veryslow", "-crf", "34", "-pix_fmt", "yuv420p", "-profile:v", "high",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-shortest"));
    }

    /** Noisy, "low-light phone" style content: grain on a dark gradient. */
    Path noisy(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "gradients=size=" + w + "x" + h + ":rate=30:duration=" + seconds + ":speed=0.02,eq=brightness=-0.25,noise=alls=18:allf=t+u",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "20", "-b:v", "1500k", "-maxrate", "1500k", "-bufsize", "3000k", "-pix_fmt", "yuv420p", "-an"));
    }

    /** No audio track at all. */
    Path silent(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "10", "-pix_fmt", "yuv420p", "-an"));
    }

    /** Mono voice-like audio (MP3 inside MP4 is legal and forces an AAC re-encode). */
    Path monoMp3(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds,
                "-f", "lavfi", "-i", "sine=frequency=220:sample_rate=44100:duration=" + seconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "10", "-pix_fmt", "yuv420p",
                "-c:a", "libmp3lame", "-b:a", "96k", "-ac", "1", "-shortest"));
    }

    /** Variable frame rate: timestamps kept, frames dropped unevenly. */
    Path vfr(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds,
                "-vf", "select='lt(mod(n\\,7)\\,4)'", "-fps_mode", "vfr",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "10", "-pix_fmt", "yuv420p", "-an"));
    }

    /** Stream-copies {@code src} adding a 90° display matrix (a phone held upright). */
    Path rotated(String name, Path src, int degrees) {
        Path out = dir.resolve(name);
        run(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-display_rotation", String.valueOf(degrees), "-i", src.toString(), "-c", "copy", out.toString()));
        return out;
    }

    /** HLG-tagged 10-bit HEVC (an iPhone HDR clip). */
    Path hlg(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds + ",format=yuv420p10le",
                "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "colorprim=bt2020:transfer=arib-std-b67:colormatrix=bt2020nc:log-level=error",
                "-tag:v", "hvc1", "-pix_fmt", "yuv420p10le", "-an"));
    }

    /** PQ (HDR10)-tagged 10-bit HEVC. */
    Path pq(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds + ",format=yuv420p10le",
                "-c:v", "libx265", "-preset", "ultrafast", "-x265-params", "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:log-level=error",
                "-tag:v", "hvc1", "-pix_fmt", "yuv420p10le", "-an"));
    }

    /** A clip carrying everything private a phone writes: GPS location, device, title, comment. */
    Path withPrivateMetadata(String name, int w, int h, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "testsrc2=size=" + w + "x" + h + ":rate=30:duration=" + seconds,
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=" + seconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "8", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "128k", "-shortest",
                "-metadata", "title=Private title", "-metadata", "location=+35.6895+139.6917/", "-metadata", "com.apple.quicktime.model=iPhone 15 Pro",
                "-metadata", "comment=secret note", "-metadata:s:v:0", "handler_name=Camera"));
    }

    // ── hostile files ─────────────────────────────────────────────────────────

    /** An ffconcat script posing as video: reads a local file and a URL if a demuxer were ever to open it. */
    Path concatPlaylist(String name) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, "ffconcat version 1.0\nfile '/etc/hosts'\nfile 'http://127.0.0.1:9/x.mp4'\n", StandardCharsets.UTF_8);
        return p;
    }

    Path hlsPlaylist(String name) throws IOException {
        Path p = dir.resolve(name);
        Files.writeString(p, "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:2.0,\nfile:///etc/hosts\n#EXTINF:2.0,\nhttp://127.0.0.1:9/seg.ts\n#EXT-X-ENDLIST\n", StandardCharsets.UTF_8);
        return p;
    }

    Path zeroBytes(String name) throws IOException {
        Path p = dir.resolve(name);
        Files.write(p, new byte[0]);
        return p;
    }

    Path truncated(String name, Path src, double keep) throws IOException {
        byte[] b = Files.readAllBytes(src);
        Path p = dir.resolve(name);
        Files.write(p, java.util.Arrays.copyOf(b, (int) (b.length * keep)));
        return p;
    }

    /** A PNG with an .mp4 extension (extension mismatch). */
    Path pngNamedMp4(String name) {
        Path png = dir.resolve(name + ".png");
        run(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x240:duration=1", "-frames:v", "1", png.toString()));
        Path p = dir.resolve(name);
        try { Files.move(png, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (IOException e) { throw new IllegalStateException(e); }
        return p;
    }

    /** Audio-only content in an .mp4 container. */
    Path audioOnly(String name, double seconds) {
        return gen(name, List.of("-f", "lavfi", "-i", "sine=frequency=330:duration=" + seconds, "-c:a", "aac", "-b:a", "96k", "-f", "mp4"));
    }

    /** A 7680×4320 single frame: an absurd resolution header (one frame, tiny file). */
    Path absurdResolution(String name) {
        return gen(name, List.of("-f", "lavfi", "-i", "color=c=gray:size=7680x4320:rate=1:duration=1", "-frames:v", "1",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "40", "-pix_fmt", "yuv420p", "-an"));
    }

    /** A file with many audio streams — beyond the allowed stream count. */
    Path manyStreams(String name, int audioStreams) {
        List<String> a = new ArrayList<>(List.of("-f", "lavfi", "-i", "testsrc2=size=160x120:rate=10:duration=1"));
        for (int i = 0; i < audioStreams; i++) { a.add("-f"); a.add("lavfi"); a.add("-i"); a.add("sine=frequency=" + (200 + i * 10) + ":duration=1"); }
        a.add("-map"); a.add("0:v");
        for (int i = 1; i <= audioStreams; i++) { a.add("-map"); a.add(i + ":a"); }
        a.addAll(List.of("-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-b:a", "32k"));
        return gen(name, a);
    }

    // ── plumbing ──────────────────────────────────────────────────────────────

    private Path gen(String name, List<String> args) {
        Path out = dir.resolve(name);
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-y"));
        // inputs/filters/codecs are all in args; the output file goes last
        cmd.addAll(args);
        cmd.add(out.toString());
        run(cmd);
        return out;
    }

    String probeJson(Path f) {
        return out(List.of(ffprobe, "-v", "error", "-show_format", "-show_streams", "-of", "json", f.toString()));
    }

    private void run(List<String> cmd) {
        String o = out(cmd);
        if (o.toLowerCase().contains("error") && !o.isBlank()) throw new IllegalStateException("corpus generation failed: " + String.join(" ", cmd) + "\n" + o);
    }

    private static String out(List<String> cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(180, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IllegalStateException("timeout: " + cmd); }
            return s;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
