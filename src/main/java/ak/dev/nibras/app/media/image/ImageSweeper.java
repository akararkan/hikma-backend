package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.Lane;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.EnumSet;

/**
 * The database is the truth, the queue is the fast path (the same rule the video pipeline follows): an image that
 * has sat in UPLOADED / PROCESSING / PARTIAL for longer than {@code stuck-after-minutes} — a lost message, a crashed
 * worker, a broker restart — is re-enqueued, up to {@code retry.max-attempts}, then marked FAILED so an operator sees it.
 */
@Slf4j
@Component
public class ImageSweeper {

    private final ImageStore store;
    private final ImageJobPublisher publisher;
    private final ImageOptimizationProperties props;

    public ImageSweeper(ImageStore store, ImageJobPublisher publisher, ImageOptimizationProperties props) {
        this.store = store; this.publisher = publisher; this.props = props;
    }

    @Scheduled(initialDelayString = "${nibras.images.sweeper-initial-ms:60000}", fixedDelayString = "${nibras.images.sweeper-interval-ms:60000}")
    public void sweep() {
        if (props.off()) return;
        try {
            for (ImageRow row : store.stuck(props.getStuckAfterMinutes(), 50)) {
                if (row.attempts() + 1 >= props.getRetry().getMaxAttempts()) {
                    store.cas(row.id(), EnumSet.of(row.status()), row.status().displayable() ? row.status() : Status.FAILED,
                            "RETRIES_EXHAUSTED", "Processing did not finish after " + props.getRetry().getMaxAttempts() + " attempts.", 1);
                    log.warn("[IMAGE-SWEEP] {} gave up after {} attempts", row.id(), row.attempts() + 1);
                    continue;
                }
                if (!store.cas(row.id(), EnumSet.of(row.status()), row.status(), null, null, 1)) continue;   // someone moved it
                for (Lane lane : Lane.values()) {
                    if (store.jobState(row.id(), lane, row.processingVersion(), row.configHash()).map("DONE"::equals).orElse(false)) continue;
                    store.ensureJob(row.id(), lane, row.processingVersion(), row.configHash());
                    store.requeueJob(row.id(), lane, row.processingVersion(), row.configHash(), "swept");
                    publisher.publish(row, lane, row.attempts() + 1);
                }
                log.info("[IMAGE-SWEEP] re-enqueued {} ({}, attempt {})", row.id(), row.status(), row.attempts() + 1);
            }
        } catch (Exception e) {
            log.warn("[IMAGE-SWEEP] sweep failed: {}", e.getMessage());
        }
    }
}
