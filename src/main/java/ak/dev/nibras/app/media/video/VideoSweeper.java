package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.media.video.VideoModel.Lane;
import ak.dev.nibras.app.media.video.VideoModel.Status;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

/**
 * The database is the truth, the queue is the fast path: a video that has sat in a working state for longer than
 * {@code stuck-after-minutes} (lost message, crashed worker, broker restart) is re-enqueued, up to
 * {@code retry.max-attempts}, then marked FAILED so an operator sees it. Also drops the temp files an OOM-killed worker
 * left behind (orphan sweeper, spec §13).
 */
@Slf4j
@Component
public class VideoSweeper {

    private final VideoStore store;
    private final VideoJobPublisher publisher;
    private final VideoProperties props;

    public VideoSweeper(VideoStore store, VideoJobPublisher publisher, VideoProperties props) {
        this.store = store; this.publisher = publisher; this.props = props;
    }

    @Scheduled(initialDelayString = "${nibras.video.sweeper-initial-ms:90000}", fixedDelayString = "${nibras.video.sweeper-interval-ms:120000}")
    public void sweep() {
        if (props.off()) return;
        try {
            for (VideoRow row : store.stuck(props.getStuckAfterMinutes(), 50)) {
                if (row.attempts() + 1 >= props.getRetry().getMaxAttempts()) {
                    store.cas(row.id(), EnumSet.of(row.status()), row.status().playableState() ? row.status() : Status.FAILED,
                            "RETRIES_EXHAUSTED", "Processing did not finish after " + props.getRetry().getMaxAttempts() + " attempts.", 1);
                    log.warn("[VIDEO-SWEEP] {} gave up after {} attempts", row.id(), row.attempts() + 1);
                    continue;
                }
                if (!store.cas(row.id(), EnumSet.of(row.status()), row.status(), null, null, 1)) continue;     // someone moved it
                for (Lane lane : new Lane[]{Lane.FAST, Lane.ENHANCE}) {
                    if (store.jobState(row.id(), lane, row.processingVersion(), row.configHash()).map("DONE"::equals).orElse(false)) continue;
                    store.ensureJob(row.id(), lane, row.processingVersion(), row.configHash());
                    store.requeueJob(row.id(), lane, row.processingVersion(), row.configHash(), "swept");
                    publisher.publish(row, lane, row.attempts() + 1);
                }
                log.info("[VIDEO-SWEEP] re-enqueued {} ({}, attempt {})", row.id(), row.status(), row.attempts() + 1);
            }
        } catch (Exception e) {
            log.warn("[VIDEO-SWEEP] sweep failed: {}", e.getMessage());
        }
    }

    /**
     * Orphan sweeper for per-job work directories (spec §13): a worker killed by the OOM-killer never reaches its
     * {@code finally}. Only the configured {@code worker.tmp-dir} is touched, only {@code video-*} directories, and only
     * those older than the longest a job may legitimately run — so a live encode is never pulled from under itself.
     * @return directories removed
     */
    @Scheduled(initialDelayString = "${nibras.video.tmp-sweep-initial-ms:600000}", fixedDelayString = "${nibras.video.tmp-sweep-interval-ms:1800000}")
    public int sweepTmp() {
        String base = props.getWorker().getTmpDir();
        if (base == null || base.isBlank()) return 0;
        Path dir = Path.of(base);
        if (!Files.isDirectory(dir)) return 0;
        long cutoff = System.currentTimeMillis() - (props.getLimits().getJobHardCeilingSeconds() + 300L) * 1000L;
        int removed = 0;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "video-*")) {
            for (Path p : ds) {
                try {
                    if (Files.isDirectory(p) && Files.getLastModifiedTime(p).toMillis() < cutoff) {
                        VideoJobProcessor.deleteTree(p);
                        removed++;
                        log.info("[VIDEO-SWEEP] removed orphaned work dir {}", p.getFileName());
                    }
                } catch (Exception e) {
                    log.debug("[VIDEO-SWEEP] could not inspect {}: {}", p, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[VIDEO-SWEEP] tmp sweep failed: {}", e.getMessage());
        }
        return removed;
    }
}
