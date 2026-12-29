package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.media.event.MediaEventPublisher;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The watchdog (spec step 05: "alert and manual fallback"). Every tick it:
 *
 * <ol>
 *   <li>takes over jobs whose worker died mid-scan (RUNNING past {@code stuck-after-minutes}) and re-queues jobs whose message
 *       was lost (QUEUED, no pending outbox row) — through the outbox, so it is the same safe path as any other publish;</li>
 *   <li>enrols assets the workflow never saw (private meanwhile, in ENFORCE);</li>
 *   <li>releases posts whose media was decided without an event reaching them;</li>
 *   <li>exports the alert gauges (SCAN_FAILED backlog, REVIEW backlog) and trims sent outbox rows;</li>
 *   <li>purges REJECTED assets whose retention has run out (an OPEN appeal always pauses the purge).</li>
 * </ol>
 */
@Slf4j
@Component
public class WorkflowSweeper {

    private final WorkflowProperties props;
    private final WorkflowStore store;
    private final ModerationWorkflowService workflow;
    private final PostPublicationGate postGate;
    private final MediaEventPublisher mediaEvents;
    private final AtomicLong scanFailed = new AtomicLong();
    private final AtomicLong inReview = new AtomicLong();

    private ContentMediaGate contentGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachContentGate(ContentMediaGate gate) { this.contentGate = gate; }

    public WorkflowSweeper(WorkflowProperties props, WorkflowStore store, ModerationWorkflowService workflow, PostPublicationGate postGate,
                           MediaEventPublisher mediaEvents, MeterRegistry meters) {
        this.props = props; this.store = store; this.workflow = workflow; this.postGate = postGate; this.mediaEvents = mediaEvents;
        meters.gauge("moderation.workflow.scan_failed.open", scanFailed);
        meters.gauge("moderation.workflow.review.open", inReview);
    }

    private QuarantineVault vault;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void attachVault(QuarantineVault vault) { this.vault = vault; }

    @Scheduled(initialDelayString = "${nibras.moderation.workflow.sweeper-initial-delay-ms:60000}",
               fixedDelayString = "${nibras.moderation.workflow.sweeper-interval-ms:60000}")
    public void sweep() {
        if (!props.getMode().active()) return;
        try { requeueStuck(); } catch (Exception e) { log.warn("[MOD-WF] stuck-job sweep failed: {}", e.getMessage()); }
        try { workflow.enrolOrphans(100); } catch (Exception e) { log.warn("[MOD-WF] orphan enrolment failed: {}", e.getMessage()); }
        try { postGate.reconcileAll(100); } catch (Exception e) { log.warn("[MOD-WF] post reconcile failed: {}", e.getMessage()); }
        if (contentGate != null) {
            try { contentGate.reconcileAll(100); } catch (Exception e) { log.warn("[MOD-WF] research / answer reconcile failed: {}", e.getMessage()); }
        }
        if (vault != null) { try { vault.reconcile(100); } catch (Exception e) { log.warn("[MOD-WF] vault reconcile failed: {}", e.getMessage()); } }
        try {
            scanFailed.set(store.countByStatus(WorkflowStatus.SCAN_FAILED.name()));
            inReview.set(store.countByStatus(WorkflowStatus.REVIEW.name()));
            if (scanFailed.get() > 0) log.warn("[MOD-WF] ALERT {} asset(s) are SCAN_FAILED and private — retry or decide manually", scanFailed.get());
            store.purgeSentOutbox(7);
        } catch (Exception e) { log.warn("[MOD-WF] gauge refresh failed: {}", e.getMessage()); }
        try { purgeExpiredRejections(); } catch (Exception e) { log.warn("[MOD-WF] rejection purge failed: {}", e.getMessage()); }
    }

    /** @return jobs re-queued */
    public int requeueStuck() {
        int n = 0;
        for (WorkflowStore.Job j : store.stuckJobs(props.getStuckAfterMinutes(), 100)) {
            store.releaseJob(j.assetId(), j.version(), "worker did not finish — taken over by the sweeper", null);
            store.enqueue(j.assetId(), WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(j.assetId(), j.version(), false), null);
            store.action(j.assetId(), "SYSTEM", "sweeper", null, "SCAN_RECOVERED", null, null, "job RUNNING past " + props.getStuckAfterMinutes() + " min", null, null, null,
                    Map.of("jobVersion", j.version(), "claimedBy", String.valueOf(j.claimedBy())));
            n++;
        }
        for (WorkflowStore.Job j : store.staleQueued(props.getStuckAfterMinutes(), 100)) {
            if (store.hasUnsentScan(j.assetId(), j.version())) continue;     // its event is still waiting in the outbox
            store.enqueue(j.assetId(), WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(j.assetId(), j.version(), false), null);
            store.action(j.assetId(), "SYSTEM", "sweeper", null, "SCAN_RECOVERED", null, null, "job QUEUED with no pending event (message lost?)", null, null, null,
                    Map.of("jobVersion", j.version()));
            n++;
        }
        if (n > 0) log.warn("[MOD-WF] sweeper re-queued {} job(s)", n);
        return n;
    }

    /** Rejected assets past their retention (and with no open appeal) are deleted through the existing async delete queue. */
    public int purgeExpiredRejections() {
        if (props.getRejectedRetentionDays() <= 0) return 0;
        int n = 0;
        for (UUID id : store.purgeDue(50)) {
            mediaEvents.publishDeleteAsset(id);
            store.clearPurge(id);
            store.action(id, "SYSTEM", "sweeper", null, "PURGED", "REJECTED", "REJECTED", "retention of " + props.getRejectedRetentionDays() + " days elapsed", null, null, null, Map.of());
            n++;
        }
        return n;
    }
}
