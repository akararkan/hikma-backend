package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.safety.Category;
import ak.dev.nibras.app.moderation.safety.FusionDecision;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.Outcome;
import ak.dev.nibras.app.moderation.safety.ReviewPriority;
import ak.dev.nibras.app.moderation.safety.SafetyRetryException;
import ak.dev.nibras.app.moderation.safety.SafetyReviewService;
import ak.dev.nibras.app.moderation.safety.SafetyScanService;
import ak.dev.nibras.app.moderation.safety.SourceNotReadyException;
import ak.dev.nibras.app.moderation.workflow.WorkflowStore.WRow;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Steps 03–05 for one queued job: claim → malware → models (images / sampled video frames) → decision → route, and on
 * failure → retry with back-off → SCAN_FAILED.
 *
 * <p><b>The two invariants.</b> (1) Exactly-once: the job claim in {@code moderation_jobs} lets one worker through; a
 * duplicate delivery finds the job RUNNING or DONE and is dropped. (2) Nothing is approved by a failure: every error path
 * ends in a retry or in SCAN_FAILED, both private, and the only way out of SCAN_FAILED is a successful scan or a person.</p>
 *
 * <p>The "Python worker" of the spec is the existing inference containers (image scorer, optionally ShieldGemma 2) reached
 * through {@link SafetyScanService#evaluate}; FFmpeg frame sampling is {@code FrameExtractor}. This class orchestrates,
 * it does not re-implement them.</p>
 */
@Slf4j
@Service
public class WorkflowScanService {

    private static final Set<WorkflowStatus> SCANNABLE = EnumSet.of(WorkflowStatus.PENDING_SCAN, WorkflowStatus.SCANNING, WorkflowStatus.SCAN_FAILED);

    private final WorkflowProperties props;
    private final WorkflowStore store;
    private final MediaModerationStore mmStore;
    private final SafetyScanService safety;
    private final SafetyReviewService review;
    private final WorkflowSourceReader reader;
    private final MalwareScanService malware;
    private final WorkflowDownstream downstream;
    private final MeterRegistry meters;

    public WorkflowScanService(WorkflowProperties props, WorkflowStore store, MediaModerationStore mmStore, SafetyScanService safety,
                               SafetyReviewService review, WorkflowSourceReader reader, MalwareScanService malware,
                               WorkflowDownstream downstream, MeterRegistry meters) {
        this.props = props; this.store = store; this.mmStore = mmStore; this.safety = safety; this.review = review;
        this.reader = reader; this.malware = malware; this.downstream = downstream; this.meters = meters;
    }

    private String workerId() {
        String w = props.getWorkerId();
        return w == null || w.isBlank() ? "wf-" + Thread.currentThread().getName() : w;
    }

    public enum Result { PROCESSED, DUPLICATE, SKIPPED, RETRY_SCHEDULED, FAILED }

    // ═════════════════════════════════════════════════════════════════════

    public Result process(WorkflowScanMessage m) {
        if (!props.getMode().active() || m == null || m.assetId() == null) return Result.SKIPPED;
        WRow row = store.find(m.assetId()).filter(WRow::workflow).orElse(null);
        if (row == null) { meters.counter("moderation.workflow.scan.dropped", "why", "no_row").increment(); return Result.SKIPPED; }
        if (m.jobVersion() != row.jobVersion()) {                          // a newer retry replaced this message's job
            meters.counter("moderation.workflow.scan.dropped", "why", "superseded").increment();
            return Result.SKIPPED;
        }
        if (!store.claimJob(m.assetId(), m.jobVersion(), workerId(), props.getStuckAfterMinutes())) {
            meters.counter("moderation.workflow.scan.duplicate").increment();
            return Result.DUPLICATE;                                       // exactly-once: someone else has it or it is done
        }
        long t0 = System.nanoTime();
        try {
            Result r = run(row, m);
            return r;
        } catch (Exception e) {
            return failure(row, m, e);
        } finally {
            meters.timer("moderation.workflow.scan.latency", "kind", row.kind() == null ? "?" : row.kind())
                    .record(java.time.Duration.ofNanos(System.nanoTime() - t0));
        }
    }

    private Result run(WRow row, WorkflowScanMessage m) throws Exception {
        UUID id = row.assetId();
        WorkflowStatus from = row.status();
        if (!SCANNABLE.contains(from)) {                                   // a person (or an earlier run) already decided
            store.finishJob(id, m.jobVersion(), "DONE", "already " + from);
            return Result.SKIPPED;
        }
        if (from != WorkflowStatus.SCANNING) {
            if (store.cas(id, EnumSet.of(from), WorkflowStatus.SCANNING, null, "PROCESSING", null, "system", false, props.getRejectedRetentionDays()) == 0) {
                store.finishJob(id, m.jobVersion(), "DONE", "changed before the scan started");
                return Result.SKIPPED;
            }
            store.action(id, "SYSTEM", "workflow", null, "SCAN_STARTED", from.name(), WorkflowStatus.SCANNING.name(), null, null, null, null,
                    Map.of("jobVersion", m.jobVersion(), "recheck", m.recheck()));
        }

        // 01 — malware, on the stored bytes
        MalwareScanner.Result mw = malwareStep(id);
        if (!mw.clean()) { rejectMalware(row, m, mw); return Result.PROCESSED; }

        // files with nothing to look at (audio, documents): approved once clean
        if (!"IMAGE".equals(row.kind()) && !"VIDEO".equals(row.kind())) {
            FusionDecision d = new FusionDecision(Outcome.APPROVED, ReviewPriority.NORMAL, List.of(), List.of(), null, false,
                    "NO_VISUAL_SCAN", List.of("kind=" + row.kind(), "malware=" + mw.engine()), 0);
            commit(row, m, WorkflowStatus.APPROVED, d, null, mw);
            return Result.PROCESSED;
        }

        // 03 — models (image scorer, optional ShieldGemma 2; video frames via FFmpeg)
        MediaModerationStore.Row mrow = mmStore.find(id).orElseThrow(() -> new IllegalStateException("moderation row vanished for " + id));
        SafetyScanService.ScanOutcome o = safety.evaluate(mrow, m.recheck());
        if (o.firstModelFailed()) throw new SafetyRetryException("the image scorer is unavailable", 0, null);

        // 04 — decision / route
        WorkflowStatus to = switch (o.decision().outcome()) {
            case APPROVED -> WorkflowStatus.APPROVED;
            case REVIEW_REQUIRED -> WorkflowStatus.REVIEW;
            case REJECTED -> WorkflowStatus.REJECTED;
        };
        commit(row, m, to, o.decision(), o, mw);
        return Result.PROCESSED;
    }

    // ── step 01 ──────────────────────────────────────────────────────────

    private MalwareScanner.Result malwareStep(UUID id) throws Exception {
        if (!malware.enabled()) return MalwareScanner.Result.clean("disabled");
        WorkflowSourceReader.Source src = reader.open(id).orElseThrow(() -> new SourceNotReadyException("no stored file to scan yet for " + id));
        try (var in = src.in()) {
            return malware.scan(in);                                       // IOException = NOT scanned → retry, never "clean"
        } catch (IOException e) {
            throw new IllegalStateException("malware scan unavailable: " + e.getMessage(), e);
        }
    }

    private void rejectMalware(WRow row, WorkflowScanMessage m, MalwareScanner.Result mw) {
        boolean review = "REVIEW".equalsIgnoreCase(props.getMalware().getOnInfected());
        FusionDecision d = new FusionDecision(review ? Outcome.REVIEW_REQUIRED : Outcome.REJECTED, ReviewPriority.TOP, List.of(), List.of(), null, false,
                "MALWARE_DETECTED", List.of("MALWARE:" + mw.signature(), "engine=" + mw.engine()), 0);
        meters.counter("moderation.workflow.malware", "result", "infected").increment();
        commit(row, m, review ? WorkflowStatus.REVIEW : WorkflowStatus.REJECTED, d, null, mw);
    }

    // ── step 04: write the decision ──────────────────────────────────────

    private void commit(WRow row, WorkflowScanMessage m, WorkflowStatus to, FusionDecision d, SafetyScanService.ScanOutcome o, MalwareScanner.Result mw) {
        UUID id = row.assetId();
        boolean enforcing = props.getMode().enforcing();
        boolean malwareHit = !mw.clean();
        String publicReason = switch (to) {
            case APPROVED -> "APPROVED";
            case REVIEW -> "UNDER_REVIEW";
            case REJECTED -> malwareHit ? "UNSAFE_FILE" : "POLICY_VIOLATION";
            default -> "PROCESSING";
        };
        String reason = cut(d.ruleFired() + " | " + String.join(",", d.reasons()), 500);
        // The status change is guarded: if a person decided meanwhile, the automatic result is discarded.
        int changed = store.cas(id, SCANNABLE, to, null, publicReason, reason, "system", to != WorkflowStatus.REVIEW, props.getRejectedRetentionDays());
        if (changed == 0) {
            store.finishJob(id, m.jobVersion(), "DONE", "a person decided first");
            meters.counter("moderation.workflow.scan.dropped", "why", "human_first").increment();
            return;
        }
        Map<Category, Double> sg2 = o == null ? null : o.sg2Scores();
        Double first = o == null ? null : o.firstScore();
        UUID caseId = null;
        if (enforcing && to == WorkflowStatus.REVIEW) {
            caseId = review.fileCase(id, row.ownerId(), "media:" + id, d, sg2, first, o == null ? "workflow" : o.modelVersion());
        }
        mmStore.markScanned(id, to.gate(), d, o == null ? Map.of("kind", row.kind(), "malware", mw.engine()) : o.coverage(), caseId, "system", enforcing);

        Map<String, Object> scores = new LinkedHashMap<>();
        if (first != null) scores.put("first.sexual", first);
        if (sg2 != null) sg2.forEach((k, v) -> scores.put("sg2." + k.name().toLowerCase(java.util.Locale.ROOT), v));
        scores.put("malware", malwareHit ? mw.signature() : mw.engine());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rule", d.ruleFired());
        detail.put("agree", d.modelsAgree());
        detail.put("categories", d.triggered().stream().map(Enum::name).toList());
        detail.put("mode", props.getMode().name());
        detail.put("enforced", enforcing);
        detail.put("plan", o == null ? null : o.plan().reason());
        String action = to == WorkflowStatus.APPROVED ? "AUTO_APPROVE" : to == WorkflowStatus.REVIEW ? "AUTO_REVIEW" : "AUTO_REJECT";
        store.action(id, "SYSTEM", "workflow", null, action, WorkflowStatus.SCANNING.name(), to.name(), reason,
                o == null ? null : o.modelVersion(), d.fusionVersion(), scores, detail);
        store.finishJob(id, m.jobVersion(), "DONE", null);
        meters.counter("moderation.workflow.decision", "outcome", to.name(), "surface", row.surface() == null ? "?" : row.surface(), "mode", props.getMode().name()).increment();

        switch (to) {
            case APPROVED -> downstream.approved(id, row.ownerId(), false);
            case REVIEW -> downstream.underReview(id, row.ownerId());
            case REJECTED -> downstream.rejected(id, row.ownerId());
            default -> { }
        }
        log.info("[MOD-WF] {} {} → {} ({}), mode={}", row.kind(), id, to, d.ruleFired(), props.getMode());
    }

    // ── step 05: failure / retry ─────────────────────────────────────────

    private Result failure(WRow row, WorkflowScanMessage m, Exception e) {
        UUID id = row.assetId();
        String err = cut(e.getClass().getSimpleName() + ": " + e.getMessage(), 500);
        int attempts = store.job(id, m.jobVersion()).map(WorkflowStore.Job::attempts).orElse(1);
        try {
            store.bumpAttempt(id, err);
            if (attempts >= props.getRetry().getMaxAttempts()) {
                int n = store.cas(id, SCANNABLE, WorkflowStatus.SCAN_FAILED, null, "SCAN_UNAVAILABLE", err, "system", false, props.getRejectedRetentionDays());
                store.finishJob(id, m.jobVersion(), "FAILED", err);
                if (n > 0) store.action(id, "SYSTEM", "workflow", null, "SCAN_FAILED", row.status().name(), WorkflowStatus.SCAN_FAILED.name(), err, null, null, null,
                        Map.of("attempts", attempts, "jobVersion", m.jobVersion()));
                meters.counter("moderation.workflow.scan_failed", "surface", row.surface() == null ? "?" : row.surface()).increment();
                log.error("[MOD-WF] ALERT scan of {} failed after {} attempts — stays PRIVATE as SCAN_FAILED (retry or decide manually): {}", id, attempts, err);
                downstream.changed(id);
                return Result.FAILED;
            }
            long minMs = e instanceof SafetyRetryException s ? s.retryAfterSeconds() * 1000L : 0L;
            long delay = Math.max(minMs, props.backoffMillis(attempts, ThreadLocalRandom.current().nextDouble()));
            OffsetDateTime next = OffsetDateTime.now().plusNanos(delay * 1_000_000L);
            store.cas(id, SCANNABLE, WorkflowStatus.PENDING_SCAN, null, "PROCESSING", null, "system", false, props.getRejectedRetentionDays());
            store.releaseJob(id, m.jobVersion(), err, next);
            store.enqueue(id, WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(id, m.jobVersion(), m.recheck()), next);
            store.action(id, "SYSTEM", "workflow", null, "SCAN_RETRY", row.status().name(), WorkflowStatus.PENDING_SCAN.name(), err, null, null, null,
                    Map.of("attempt", attempts, "nextAt", next.toString(), "delayMs", delay));
            meters.counter("moderation.workflow.scan_retry").increment();
            log.warn("[MOD-WF] scan of {} failed (attempt {}/{}), retry in {} ms: {}", id, attempts, props.getRetry().getMaxAttempts(), delay, err);
            return Result.RETRY_SCHEDULED;
        } catch (Exception inner) {
            // The bookkeeping itself failed (database down). The job stays RUNNING; the sweeper takes it over after stuck-after-minutes.
            log.error("[MOD-WF] could not record the failure of {}: {} (original: {})", id, inner.getMessage(), err);
            return Result.FAILED;
        }
    }

    private static String cut(String s, int n) { return s == null ? null : s.length() <= n ? s : s.substring(0, n); }
}
