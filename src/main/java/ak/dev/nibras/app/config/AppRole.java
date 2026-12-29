package ak.dev.nibras.app.config;

import java.util.Locale;

/**
 * Which part of the platform THIS process runs ({@code nibras.role}, environment {@code NIBRAS_ROLE}).
 *
 * <p>One jar, several deployments. With a single instance nothing needs to be said ({@link #ALL}, the default, behaves
 * exactly as before). Once the video pipeline gets its own container — the spec's "the API process never runs FFmpeg" —
 * two processes share the same code, and every {@code @Scheduled} job in the application would otherwise run in both
 * (sweepers republishing the same stuck rows twice, the retention job deleting twice). The role decides who runs what:</p>
 *
 * <table>
 *   <caption>roles</caption>
 *   <tr><th>role</th><th>scheduled jobs</th><th>video encode consumers</th></tr>
 *   <tr><td>{@code all} (default)</td><td>every job</td><td>only if {@code nibras.video.worker.enabled}</td></tr>
 *   <tr><td>{@code api}</td><td>every job EXCEPT the video pipeline's (they belong to the worker)</td><td>never — startup fails if enabled</td></tr>
 *   <tr><td>{@code video-worker}</td><td>ONLY the video pipeline's jobs</td><td>required — startup fails if disabled</td></tr>
 * </table>
 *
 * <p>The video worker still boots the whole Spring context (same jar), so it must not be routed any traffic: keep it on the
 * internal network. Its Rabbit listeners other than the video lanes are switched off by the compose service
 * ({@code SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=false}; the video lanes opt back in explicitly).</p>
 */
public enum AppRole {
    ALL, API, VIDEO_WORKER;

    /** The package whose {@code @Scheduled} jobs belong to the video-worker role. */
    static final String VIDEO_PACKAGE = "ak.dev.nibras.app.media.video.";

    public static AppRole of(String raw) {
        if (raw == null || raw.isBlank()) return ALL;
        String v = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (v) {
            case "all", "single" -> ALL;
            case "api" -> API;
            case "video-worker", "videoworker", "worker" -> VIDEO_WORKER;
            default -> throw new IllegalStateException("nibras.role must be one of all | api | video-worker, got '" + raw + "'");
        };
    }

    /** Should a {@code @Scheduled} method of this class run in a process with this role? */
    public boolean runsScheduled(Class<?> target) { return runsScheduled(target == null ? null : target.getName()); }

    /** Same, by class name — what is left of a task once Spring has wrapped it (its {@code toString()} starts with the class). */
    public boolean runsScheduled(String className) {
        if (this == ALL || className == null) return true;
        boolean video = className.startsWith(VIDEO_PACKAGE);
        return this == VIDEO_WORKER ? video : !video;
    }

    /** Startup consistency: the API role must never encode; the worker role is useless without the consumers. */
    public void validate(boolean videoWorkerEnabled) {
        if (this == API && videoWorkerEnabled)
            throw new IllegalStateException("nibras.role=api must not run the video worker (nibras.video.worker.enabled=true): the API never runs FFmpeg");
        if (this == VIDEO_WORKER && !videoWorkerEnabled)
            throw new IllegalStateException("nibras.role=video-worker needs nibras.video.worker.enabled=true, otherwise nothing would consume the video queues");
    }
}
