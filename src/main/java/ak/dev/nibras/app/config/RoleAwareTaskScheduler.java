package ak.dev.nibras.app.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.Trigger;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The scheduler behind every {@code @Scheduled} job, made role-aware (see {@link AppRole}): a job the current role does not
 * own is registered as a no-op, so two deployments of the same jar never both run it. Jobs the role owns run exactly as
 * on the plain scheduler. Role {@code all} (the default) filters nothing.
 */
@Slf4j
public class RoleAwareTaskScheduler extends ThreadPoolTaskScheduler {

    private final AppRole role;

    public RoleAwareTaskScheduler(AppRole role) { this.role = role == null ? AppRole.ALL : role; }

    public AppRole role() { return role; }

    /**
     * Spring wraps a task before it reaches the scheduler (an outcome-tracking runnable since 6.2), so the
     * {@code ScheduledMethodRunnable} is not always what arrives. Its {@code toString()} is "declaringClass.method" and the
     * wrapper delegates to it, which makes the class name available either way.
     */
    private boolean skip(Runnable task) {
        if (role == AppRole.ALL || task == null) return false;
        String what = task instanceof ScheduledMethodRunnable m
                ? m.getMethod().getDeclaringClass().getName() + "." + m.getMethod().getName()
                : String.valueOf(task);
        boolean run = role.runsScheduled(what);
        if (!run) log.info("[ROLE] {} does not run {} (it belongs to another role)", role, what);
        return !run;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
        return skip(task) ? Skipped.INSTANCE : super.schedule(task, trigger);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
        return skip(task) ? Skipped.INSTANCE : super.schedule(task, startTime);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
        return skip(task) ? Skipped.INSTANCE : super.scheduleAtFixedRate(task, startTime, period);
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
        return skip(task) ? Skipped.INSTANCE : super.scheduleAtFixedRate(task, period);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
        return skip(task) ? Skipped.INSTANCE : super.scheduleWithFixedDelay(task, startTime, delay);
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
        return skip(task) ? Skipped.INSTANCE : super.scheduleWithFixedDelay(task, delay);
    }

    /** What a skipped registration hands back: already cancelled, never runs, cancelling again is harmless. */
    static final class Skipped implements ScheduledFuture<Object> {
        static final Skipped INSTANCE = new Skipped();
        @Override public long getDelay(TimeUnit unit) { return 0; }
        @Override public int compareTo(Delayed o) { return 0; }
        @Override public boolean cancel(boolean mayInterruptIfRunning) { return true; }
        @Override public boolean isCancelled() { return true; }
        @Override public boolean isDone() { return true; }
        @Override public Object get() { throw new java.util.concurrent.CancellationException("skipped by role"); }
        @Override public Object get(long timeout, TimeUnit unit) { throw new java.util.concurrent.CancellationException("skipped by role"); }
    }
}
