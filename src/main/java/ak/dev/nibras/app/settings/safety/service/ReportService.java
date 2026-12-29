package ak.dev.nibras.app.settings.safety.service;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.SettingsMessages;
import ak.dev.nibras.app.settings.safety.entity.Report;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.enums.Resolution;
import ak.dev.nibras.app.settings.safety.repository.ReportRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Report intake and the reporter-facing side of the moderation state machine
 * (spec §18). The reporter only ever sees their own reports and a coarse
 * outcome; the concrete {@link Resolution} taken against the target stays
 * private.
 */
@Service
@RequiredArgsConstructor
public class ReportService {

    private static final List<ReportState> OPEN_STATES =
            List.of(ReportState.SUBMITTED, ReportState.TRIAGED);

    private final ReportRepository repo;
    private final RateLimiter rateLimiter;
    private final ReportEvidenceService evidenceService;
    /** A report on a post / story / user re-checks the media it shows (ShieldGemma brief §5.2). Optional + inert when the layer is off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.safety.ReportedMediaRescanner mediaRescanner;
    /** Text moderation v2: a report on a message, comment, post or profile keeps a text copy for the reviewer and asks for a rescan. Optional; inert while the surfaces are off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.text.effect.ReportedTextRescanner textRescanner;

    @Transactional
    public Report submit(UUID reporterId, ReportTargetType targetType, UUID targetId,
                         ReportReason reason, String details) {
        return submit(reporterId, targetType, targetId, null, reason, details);
    }

    /**
     * Full intake — {@code targetRef} carries non-UUID targets (chat message
     * Snowflakes), fixing the defect where a MESSAGE report could not
     * reference its target at all. Exactly one of id/ref must be present.
     */
    @Transactional
    public Report submit(UUID reporterId, ReportTargetType targetType, UUID targetId,
                         String targetRef, ReportReason reason, String details) {
        rateLimiter.check("safety:report", reporterId, 20, Duration.ofHours(1));

        if (targetId == null && (targetRef == null || targetRef.isBlank())) {
            throw new ak.dev.nibras.app.common.exception.BadRequestException(
                    SettingsMessages.TARGET_REQUIRED_MSG, SettingsMessages.TARGET_REQUIRED);
        }
        String ref = targetId != null ? targetId.toString() : targetRef.trim();
        String groupKey = ref + ":" + reason.name();

        // Dedup: an open report by this reporter for the same group is reused
        // rather than duplicated — one queue item, not many identical rows.
        boolean[] fresh = {false};
        Report report = repo.findFirstByReporterIdAndGroupKeyAndStateIn(reporterId, groupKey, OPEN_STATES)
                .orElseGet(() -> { fresh[0] = true; return repo.save(Report.builder()
                        .reporterId(reporterId)
                        .targetType(targetType)
                        .targetId(targetId)
                        .targetRef(targetId == null ? ref : null)
                        .reason(reason)
                        .details(details != null && details.length() > 1000
                                ? details.substring(0, 1000) : details)
                        .state(ReportState.SUBMITTED)
                        .resolution(Resolution.NONE)
                        .groupKey(groupKey)
                        .build()); });

        // Evidence freezes at submit — comments hard-delete, stories TTL out,
        // profiles are editable. One snapshot per group (first report wins).
        evidenceService.snapshotIfAbsent(report);
        if (fresh[0] && targetId != null && mediaRescanner != null) rescanAfterCommit(targetType, targetId);
        if (fresh[0] && textRescanner != null) textRescanAfterCommit(targetType, targetId, targetId == null ? ref : null);
        return report;
    }

    /** Runs the media re-check once the report row is committed (and never inside the reporter's request path on failure). */
    private void rescanAfterCommit(ReportTargetType type, UUID targetId) {
        Runnable job = () -> {
            try { mediaRescanner.onReport(type.name(), targetId); }
            catch (Exception ignored) { /* the report itself has already succeeded */ }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { job.run(); }
                    });
        } else {
            job.run();
        }
    }

    /** Same shape as {@link #rescanAfterCommit}: the reporter's request never waits for it and never fails because of it. */
    private void textRescanAfterCommit(ReportTargetType type, UUID targetId, String targetRef) {
        Runnable job = () -> {
            try { textRescanner.onReport(type.name(), targetId, targetRef); }
            catch (Exception ignored) { /* the report itself has already succeeded */ }
        };
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCommit() { job.run(); }
                    });
        } else {
            job.run();
        }
    }

    @Transactional(readOnly = true)
    public Page<Report> myReports(UUID reporterId, Pageable pageable) {
        return repo.findByReporterIdOrderByCreatedAtDesc(reporterId, pageable);
    }

    @Transactional
    public Report appeal(UUID reporterId, UUID reportId) {
        Report r = repo.findById(reportId)
                .orElseThrow(() -> new ResourceNotFoundException("Report", "id", reportId));
        if (r.getReporterId() == null || !r.getReporterId().equals(reporterId)) {
            throw new ForbiddenException(SettingsMessages.NOT_REPORTER_MSG, SettingsMessages.NOT_REPORTER);
        }
        if (r.getState() != ReportState.ACTIONED && r.getState() != ReportState.DISMISSED) {
            throw new ConflictException(
                    SettingsMessages.REPORT_NOT_APPEALABLE_MSG, SettingsMessages.REPORT_NOT_APPEALABLE);
        }
        r.setState(ReportState.APPEALED);
        return repo.save(r);
    }
}
