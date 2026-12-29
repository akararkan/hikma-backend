package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The daily purge of posts whose 30 days in "Recently deleted" are over ({@code docs/post-actions/PHASE1_BACKEND.md}).
 *
 * <ul>
 *   <li>Idempotent: a purge that already happened finds nothing to do, and a crash half way is finished by the next run (the
 *       queue row says what is left).</li>
 *   <li>Batched: {@code post-actions.purge.batch} posts per pass, at most {@code MAX_PASSES} passes per run.</li>
 *   <li>A post with an OPEN report is not purged until the report closes or 30 more days pass (a "Delete forever" copy kept for
 *       the moderators the same, from the day it was asked).</li>
 *   <li>Files that could not be removed are retried here until they are gone.</li>
 *   <li>Honors the ops pause switch (job key {@code post-purge}); logs counts only.</li>
 * </ul>
 * Like every {@code @Scheduled} job here it assumes one scheduler instance; two simultaneous runs only waste work.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostPurgeJob {

    public static final String JOB = "post-purge";
    static final int MAX_PASSES = 20;

    private final PostPurgeQueue queue;
    private final PostPurgeService purger;
    private final JobRunRecorder jobRunRecorder;
    private final JobPauseRegistry jobPause;

    @Value("${app.post-actions.purge.batch:100}")
    private int batch = 100;

    @Scheduled(cron = "${app.post-actions.purge.cron:0 15 4 * * *}")
    public void run() {
        if (jobPause.isPaused(JOB)) return;
        jobRunRecorder.record(JOB, null, () -> runOnce(Instant.now()));
    }

    /** One run at the given moment (tests pass a fake clock). */
    public JobRunRecorder.JobStats runOnce(Instant now) {
        int purged = 0, filesDone = 0, deferred = 0, failed = 0;

        // 1. files left from earlier runs
        for (PostPurgeQueue.Entry e : queue.filesPending(batch)) {
            try {
                if (purger.retryFiles(e) == PostPurgeService.Result.PURGED) filesDone++; else failed++;
            } catch (Exception ex) {
                failed++;
                log.warn("[POST-PURGE-JOB] file retry for {} failed ({})", e.postId(), ex.getClass().getSimpleName());
            }
        }

        // 2. rows that are due
        Set<UUID> skipped = new HashSet<>();
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            List<PostPurgeQueue.Entry> due = queue.due(now, batch);
            int progress = 0;
            for (PostPurgeQueue.Entry e : due) {
                if (skipped.contains(e.postId())) continue;
                try {
                    if (postponed(e, now)) { skipped.add(e.postId()); deferred++; queue.checked(e.postId(), now); continue; }
                    PostPurgeService.Result r = purger.purge(e.postId(), true, now);
                    progress++;
                    if (r == PostPurgeService.Result.FILES_PENDING) failed++; else purged++;
                } catch (Exception ex) {
                    skipped.add(e.postId());
                    failed++;
                    log.warn("[POST-PURGE-JOB] purge of {} failed ({})", e.postId(), ex.getClass().getSimpleName());
                }
            }
            if (progress == 0 || due.size() < batch) break;
        }
        if (purged + filesDone + deferred + failed > 0) {
            log.info("[POST-PURGE-JOB] purged {}, files finished {}, kept for open reports {}, failed {}", purged, filesDone, deferred, failed);
        }
        return new JobRunRecorder.JobStats(purged + filesDone, failed);
    }

    /** An open report keeps the post: a held copy until its hold ends, any other post for 30 days past its purge date. */
    private boolean postponed(PostPurgeQueue.Entry e, Instant now) {
        Instant until = e.moderatorHold()
                ? (e.holdUntil() != null ? e.holdUntil() : e.purgeAfter())
                : e.purgeAfter().plus(PostPurgeService.HOLD);
        return now.isBefore(until) && purger.hasOpenReport(e.postId());
    }
}
