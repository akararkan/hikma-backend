package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.create.CreateProperties;
import ak.dev.nibras.app.create.job.PublishJobDtos.JobView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Server-sent events for one job (docs/create/CREATE_FLOW.md section 2.7). {@code event: job} carries the full job on connect
 * and on every state or progress change (progress throttled to one event per second), {@code event: heartbeat} every 25 s,
 * {@code event: end} when the job is terminal. Ownership is checked by the caller on connect, and an event only ever goes to
 * subscribers of the job's OWNER.
 *
 * <p>Several app instances are safe: a short tick re-reads the job for each connected subscriber, so a change made by the
 * sweeper of ANOTHER instance still reaches the stream within a couple of seconds. Polling {@code GET /{id}} stays a complete
 * fallback.</p>
 */
@Slf4j
@Component
public class PublishJobEvents {

    private static final long HEARTBEAT_MS = 25_000;

    private static final class Sub {
        final SseEmitter emitter;
        final UUID userId;
        volatile String fingerprint = "";
        volatile long lastSent = 0;
        volatile long lastBeat = System.currentTimeMillis();
        Sub(SseEmitter e, UUID u) { this.emitter = e; this.userId = u; }
    }

    private final Map<UUID, List<Sub>> subs = new ConcurrentHashMap<>();
    private final CreateProperties props;
    private final PublishJobService service;

    public PublishJobEvents(CreateProperties props, @Lazy PublishJobService service) { this.props = props; this.service = service; }

    /** The caller has already confirmed {@code userId} owns {@code jobId}; {@code first} is sent at once. */
    public SseEmitter subscribe(UUID jobId, UUID userId, JobView first) {
        SseEmitter emitter = newEmitter();
        Sub sub = new Sub(emitter, userId);
        List<Sub> list = subs.computeIfAbsent(jobId, k -> new CopyOnWriteArrayList<>());
        list.add(sub);
        Runnable drop = () -> remove(jobId, sub);
        emitter.onCompletion(drop);
        emitter.onTimeout(drop);
        emitter.onError(e -> drop.run());
        send(jobId, sub, first, true);
        return emitter;
    }

    /** Overridable so a test can watch what is sent. */
    SseEmitter newEmitter() { return new SseEmitter(0L); }

    /** Called when a job changed on THIS instance; other instances catch up through {@link #tick()}. */
    public void publish(UUID ownerId, JobView view) {
        List<Sub> list = subs.get(view.id());
        if (list == null) return;
        for (Sub s : list) {
            if (s.userId.equals(ownerId)) send(view.id(), s, view, false);
        }
    }

    private void send(UUID jobId, Sub s, JobView v, boolean force) {
        String fp = fingerprint(v);
        long now = System.currentTimeMillis();
        boolean changed = !fp.equals(s.fingerprint);
        boolean stateChanged = !stateKey(fp).equals(stateKey(s.fingerprint));
        if (!force && !changed) return;
        boolean progressOnly = changed && !stateChanged && !v.state().equals("PUBLISHED");
        if (!force && progressOnly && now - s.lastSent < props.getSweeper().getProgressEventMinIntervalMs()) return;
        try {
            s.emitter.send(SseEmitter.event().id(String.valueOf(v.updatedAt() == null ? now : v.updatedAt().toEpochMilli()))
                    .name("job").data(v));
            s.fingerprint = fp; s.lastSent = now; s.lastBeat = now;
            if (isTerminal(v.state())) {
                s.emitter.send(SseEmitter.event().name("end").data(Map.of("state", v.state())));
                s.emitter.complete();
            }
        } catch (IOException | IllegalStateException e) {
            remove(jobId, s);
        }
    }

    /** Re-read each subscribed job (cross-instance catch-up) and send the heartbeat. */
    @Scheduled(fixedDelayString = "${nibras.create.sweeper.events-tick-ms:2000}")
    public void tick() {
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, List<Sub>> e : subs.entrySet()) {
            List<Sub> list = e.getValue();
            if (list.isEmpty()) { subs.remove(e.getKey(), list); continue; }
            JobView v = null;
            for (Sub s : list) {
                try {
                    if (v == null) v = service.viewForStream(s.userId, e.getKey());
                    if (v == null) { s.emitter.complete(); continue; }
                    send(e.getKey(), s, v, false);
                    if (now - s.lastBeat >= HEARTBEAT_MS) {
                        s.emitter.send(SseEmitter.event().name("heartbeat").data("{}"));
                        s.lastBeat = now;
                    }
                } catch (IOException | IllegalStateException ex) {
                    remove(e.getKey(), s);
                } catch (RuntimeException ex) {
                    log.debug("[CREATE] stream tick for {} skipped: {}", e.getKey(), ex.getMessage());
                }
            }
        }
    }

    public int subscriberCount() { return subs.values().stream().mapToInt(List::size).sum(); }

    private void remove(UUID jobId, Sub s) {
        List<Sub> list = subs.get(jobId);
        if (list != null) { list.remove(s); if (list.isEmpty()) subs.remove(jobId, list); }
    }

    private static String stateKey(String fingerprint) {
        int i = fingerprint.indexOf('#');
        return i < 0 ? fingerprint : fingerprint.substring(0, i);
    }

    static boolean isTerminal(String state) {
        return switch (state) { case "PUBLISHED", "CANCELLED", "REJECTED", "FAILED_FINAL" -> true; default -> false; };
    }

    /** state + items on one side of '#', the progress percent on the other, so a progress-only change can be throttled. */
    static String fingerprint(JobView v) {
        StringBuilder sb = new StringBuilder(v.state()).append('|').append(v.failCode()).append('|').append(v.targetId());
        v.items().forEach(i -> sb.append('|').append(i.state()));
        return sb.append('#').append(v.progressPct()).append('|')
                .append(v.items().stream().mapToLong(PublishJobDtos.ItemView::bytesConfirmed).sum()).toString();
    }
}
