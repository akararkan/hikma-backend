package ak.dev.nibras.app.media.video;

import lombok.extern.slf4j.Slf4j;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Runs one external command the way the video pipeline needs it (spec §13): argument array only (no shell), a hard
 * wall-clock timeout, cooperative cancellation (the post was deleted mid-encode), and — on timeout or cancel — the whole
 * <b>process tree</b> is killed, not just the direct child. Output is drained concurrently with a capture cap so a chatty
 * encoder can never block on a full pipe.
 */
@Slf4j
public final class ProcessRunner {

    private ProcessRunner() { }

    private static final int CAPTURE_CAP = 256 * 1024;

    public record Result(int exitCode, String output, boolean timedOut, boolean cancelled) {
        public boolean ok() { return exitCode == 0 && !timedOut && !cancelled; }
    }

    public static Result run(List<String> cmd, Path workDir, int timeoutSeconds, BooleanSupplier cancelled) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
            if (workDir != null) pb.directory(workDir.toFile());
            p = pb.start();
            StringBuilder out = new StringBuilder();
            Thread drain = drain(p.getInputStream(), out);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, timeoutSeconds));
            boolean wasCancelled = false;
            while (true) {
                if (p.waitFor(200, TimeUnit.MILLISECONDS)) break;
                if (cancelled != null && cancelled.getAsBoolean()) { wasCancelled = true; break; }
                if (System.nanoTime() > deadline) break;
            }
            if (p.isAlive()) {
                killTree(p);
                drain.join(2000);
                synchronized (out) {
                    return new Result(-1, out.toString(), !wasCancelled, wasCancelled);
                }
            }
            drain.join(5000);
            synchronized (out) {
                return new Result(p.exitValue(), out.toString(), false, false);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (p != null) killTree(p);
            return new Result(-1, "interrupted", false, true);
        } catch (Exception e) {
            if (p != null) killTree(p);
            log.warn("[VIDEO-PROC] could not run {}: {}", cmd.isEmpty() ? "?" : cmd.get(0), e.getMessage());
            return new Result(-1, String.valueOf(e.getMessage()), false, false);
        }
    }

    static void killTree(Process p) {
        try {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) { /* best effort */ }
        p.destroyForcibly();
    }

    private static Thread drain(InputStream in, StringBuilder sink) {
        Thread t = new Thread(() -> {
            try (in) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    synchronized (sink) {
                        if (sink.length() < CAPTURE_CAP) sink.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) { /* pipe closes when the process dies */ }
        }, "video-proc-drain");
        t.setDaemon(true);
        t.start();
        return t;
    }
}
