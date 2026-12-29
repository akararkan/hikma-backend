package ak.dev.nibras.app.moderation.safety;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Safety net for the queue: re-publishes assets that are still PENDING long after enrolment (a lost message, a worker
 * crash, a failed publish), exports the oldest-pending age as a gauge (alert on it), and applies the retention window.
 * Does nothing unless the layer is active.
 */
@Slf4j
@Component
public class SafetySweeper {

    private final ShieldGemmaProperties props;
    private final MediaModerationStore store;
    private final SafetyScanPublisher publisher;
    private final AtomicLong oldestPendingMin = new AtomicLong();

    public SafetySweeper(ShieldGemmaProperties props, MediaModerationStore store, SafetyScanPublisher publisher, MeterRegistry meters) {
        this.props = props; this.store = store; this.publisher = publisher;
        meters.gauge("safety.pending.oldest_minutes", oldestPendingMin);
    }

    @Scheduled(initialDelayString = "${nibras.moderation.sweeper.initial-delay-ms:60000}",
               fixedDelayString = "${nibras.moderation.sweeper.interval-ms:300000}")
    public void sweepStuck() {
        if (!props.active()) return;
        try {
            List<MediaModerationStore.Row> stuck = store.stuckPending(props.getQueue().getStuckAfterMinutes(), 200);
            for (MediaModerationStore.Row r : stuck) {
                publisher.publishScan(r.assetId(), false, r.holdRequired());
                store.touch(r.assetId());
            }
            if (!stuck.isEmpty()) log.warn("[SAFETY] re-published {} stuck PENDING asset(s)", stuck.size());
            Object oldest = store.stats(1).get("oldestPendingMinutes");
            oldestPendingMin.set(oldest instanceof Number n ? n.longValue() : 0);
        } catch (Exception e) {
            log.warn("[SAFETY] sweep failed: {}", e.getMessage());
        }
    }

    @Scheduled(cron = "${nibras.moderation.retention.cron:0 40 3 * * *}")
    public void retention() {
        if (props.getRetentionDays() <= 0) return;
        try {
            int n = store.deleteOlderThan(props.getRetentionDays());
            if (n > 0) log.info("[SAFETY] retention removed {} row(s) older than {} days", n, props.getRetentionDays());
        } catch (Exception e) {
            log.warn("[SAFETY] retention failed: {}", e.getMessage());
        }
    }
}
