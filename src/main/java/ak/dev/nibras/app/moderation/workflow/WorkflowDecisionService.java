package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.workflow.WorkflowStore.WRow;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Human decisions and overrides (spec: "audited overrides", "POST /admin/moderation/{id}/decision").
 *
 * <ul>
 *   <li>The reason is <b>mandatory</b> and is written WITH the decision into the append-only {@code moderation_actions}.</li>
 *   <li>The caller must send the {@code version} (revision) it looked at; a stale one is a 409 — two moderators cannot
 *       silently overwrite each other.</li>
 *   <li>Idempotent: repeating a decision that already holds changes nothing and writes nothing.</li>
 *   <li>A decision on a file whose appeal is OPEN also resolves the appeal (OVERTURNED when approved, UPHELD when not).</li>
 * </ul>
 */
@Slf4j
@Service
public class WorkflowDecisionService {

    public enum Action { APPROVE, REJECT, RETRY }

    public record Actor(UUID id, String name, boolean admin) {
        String type() { return admin ? "ADMIN" : "REVIEWER"; }
    }

    public record Result(UUID assetId, WorkflowStatus status, int version, boolean changed, String appealStatus) {}

    static final int MIN_REASON = 5;

    private static final Set<WorkflowStatus> APPROVE_FROM = EnumSet.of(WorkflowStatus.REVIEW, WorkflowStatus.REJECTED, WorkflowStatus.SCAN_FAILED,
            WorkflowStatus.PENDING_SCAN, WorkflowStatus.SCANNING);
    private static final Set<WorkflowStatus> REJECT_FROM = EnumSet.of(WorkflowStatus.REVIEW, WorkflowStatus.SCAN_FAILED, WorkflowStatus.PENDING_SCAN,
            WorkflowStatus.SCANNING, WorkflowStatus.APPROVED);
    private static final Set<WorkflowStatus> RETRY_FROM = EnumSet.of(WorkflowStatus.SCAN_FAILED, WorkflowStatus.REVIEW, WorkflowStatus.REJECTED);   // never take an APPROVED file down by re-scanning: that is REJECT

    private final WorkflowProperties props;
    private final WorkflowStore store;
    private final WorkflowDownstream downstream;
    private final ModerationCaseRepository cases;
    private final MeterRegistry meters;

    public WorkflowDecisionService(WorkflowProperties props, WorkflowStore store, WorkflowDownstream downstream,
                                   ModerationCaseRepository cases, MeterRegistry meters) {
        this.props = props; this.store = store; this.downstream = downstream; this.cases = cases; this.meters = meters;
    }

    /** True when the asset is in the workflow (so a case-screen decision must be routed here). */
    public boolean handles(UUID assetId) {
        return props.getMode().active() && store.find(assetId).filter(WRow::workflow).isPresent();
    }

    // ── the endpoint's entry point ───────────────────────────────────────

    @Transactional
    public Result decide(UUID assetId, String actionRaw, String reason, Integer version, Actor actor) {
        Action action = parseAction(actionRaw);
        String why = reason == null ? "" : reason.trim();
        if (why.length() < MIN_REASON) throw new BadRequestException("A reason of at least " + MIN_REASON + " characters is required.", "DECISION_REASON_REQUIRED");
        if (version == null) throw new BadRequestException("version is required (the revision you reviewed).", "DECISION_VERSION_REQUIRED");
        WRow row = store.find(assetId).filter(WRow::workflow).orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
        return apply(row, action, why, version, actor);
    }

    /**
     * A person decided the MEDIA_IMAGE case in the existing review screen. Same rules, no version/reason from the caller
     * (the case carries its own), and the case's author-visible effects stay the case service's business.
     */
    @Transactional
    public Result onCaseDecision(UUID assetId, boolean approved, String by) {
        WRow row = store.find(assetId).filter(WRow::workflow).orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
        return apply(row, approved ? Action.APPROVE : Action.REJECT, "decided in the moderation review queue", null,
                new Actor(null, by == null ? "reviewer" : by, false));
    }

    /** Operator retry (also used by the sweeper's "retry scan" button): a new job version, status back to PENDING_SCAN. */
    @Transactional
    public Result retryScan(UUID assetId, String reason, Integer version, Actor actor) {
        WRow row = store.find(assetId).filter(WRow::workflow).orElseThrow(() -> new ResourceNotFoundException("Media", "id", assetId));
        return apply(row, Action.RETRY, reason == null || reason.isBlank() ? "manual retry" : reason.trim(), version, actor);
    }

    // ── core ─────────────────────────────────────────────────────────────

    private Result apply(WRow row, Action action, String reason, Integer expectedVersion, Actor actor) {
        UUID id = row.assetId();
        WorkflowStatus from = row.status();
        WorkflowStatus target = switch (action) { case APPROVE -> WorkflowStatus.APPROVED; case REJECT -> WorkflowStatus.REJECTED; case RETRY -> WorkflowStatus.PENDING_SCAN; };

        if (action == Action.REJECT && from == target && "OPEN".equals(row.appealStatus())) {
            return upholdAppeal(row, reason, expectedVersion, actor);      // the file stays restricted; the appeal is answered
        }
        if (action != Action.RETRY && from == target) {                       // idempotent: it already holds
            return new Result(id, from, row.revision(), false, row.appealStatus());
        }
        Set<WorkflowStatus> allowed = switch (action) { case APPROVE -> APPROVE_FROM; case REJECT -> REJECT_FROM; case RETRY -> RETRY_FROM; };
        if (!allowed.contains(from)) throw new ConflictException("Cannot " + action.name().toLowerCase(Locale.ROOT) + " a file that is " + from + ".");
        if (expectedVersion != null && expectedVersion != row.revision())
            throw new ConflictException("This record was changed by someone else (version " + row.revision() + ", you had " + expectedVersion + "). Reload and decide again.");

        boolean wasHeld = from == WorkflowStatus.REVIEW || from == WorkflowStatus.REJECTED || from == WorkflowStatus.SCAN_FAILED;
        // an override = a person contradicting the standing decision (takedown of an approved file, or release of a rejected one)
        boolean override = (from == WorkflowStatus.APPROVED && target == WorkflowStatus.REJECTED) || (from == WorkflowStatus.REJECTED && target == WorkflowStatus.APPROVED);
        String publicReason = switch (target) { case APPROVED -> "APPROVED"; case REJECTED -> "POLICY_VIOLATION"; default -> "PROCESSING"; };

        int changed = store.cas(id, EnumSet.of(from), target, expectedVersion, publicReason, reason, actor.name(), action != Action.RETRY, props.getRejectedRetentionDays());
        if (changed == 0) throw new ConflictException("This record was changed by someone else. Reload and decide again.");

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("override", override);
        detail.put("surface", row.surface());
        if (action == Action.RETRY) {
            int v = store.newJobVersion(id, row.kind());
            store.setJobVersion(id, v);
            store.enqueue(id, WorkflowScanMessage.EVENT_SCAN, new WorkflowScanMessage(id, v, true), null);
            detail.put("jobVersion", v);
            store.action(id, actor.type(), actor.name(), actor.id(), "RETRY_SCAN", from.name(), target.name(), reason, null, row.fusionVersion(), null, detail);
            downstream.changed(id);
            meters.counter("moderation.workflow.decision", "action", "retry").increment();
            return new Result(id, target, row.revision() + 1, true, row.appealStatus());
        }

        store.action(id, actor.type(), actor.name(), actor.id(), action == Action.APPROVE ? "MANUAL_APPROVE" : "MANUAL_REJECT",
                from.name(), target.name(), reason, null, row.fusionVersion(), null, detail);
        String appeal = row.appealStatus();
        if ("OPEN".equals(appeal)) {
            boolean overturned = action == Action.APPROVE;
            if (store.resolveAppeal(id, overturned, actor.name()) > 0) {
                appeal = overturned ? "OVERTURNED" : "UPHELD";
                store.action(id, actor.type(), actor.name(), actor.id(), overturned ? "APPEAL_OVERTURNED" : "APPEAL_UPHELD", from.name(), target.name(), reason, null, row.fusionVersion(), null, detail);
                meters.counter("moderation.workflow.appeal", "event", overturned ? "overturned" : "upheld").increment();
            }
        }
        closeCase(row.caseId(), action == Action.APPROVE, actor.name());
        if (action == Action.APPROVE) downstream.approved(id, row.ownerId(), wasHeld); else downstream.rejected(id, row.ownerId());
        meters.counter("moderation.workflow.decision", "action", action.name().toLowerCase(Locale.ROOT), "override", String.valueOf(override)).increment();
        return new Result(id, target, row.revision() + 1, true, appeal);
    }

    /** REJECT on an already-REJECTED file whose appeal is OPEN: nothing changes for the file, the appeal is UPHELD (and audited). */
    private Result upholdAppeal(WRow row, String reason, Integer expectedVersion, Actor actor) {
        UUID id = row.assetId();
        if (expectedVersion != null && expectedVersion != row.revision())
            throw new ConflictException("This record was changed by someone else (version " + row.revision() + ", you had " + expectedVersion + "). Reload and decide again.");
        if (store.resolveAppeal(id, false, actor.name()) == 0) throw new ConflictException("The appeal was already answered. Reload.");
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("override", false);
        detail.put("surface", row.surface());
        store.action(id, actor.type(), actor.name(), actor.id(), "MANUAL_REJECT", row.status().name(), row.status().name(), reason, null, row.fusionVersion(), null, detail);
        store.action(id, actor.type(), actor.name(), actor.id(), "APPEAL_UPHELD", row.status().name(), row.status().name(), reason, null, row.fusionVersion(), null, detail);
        meters.counter("moderation.workflow.appeal", "event", "upheld").increment();
        return new Result(id, row.status(), row.revision() + 1, true, "UPHELD");
    }

    /** Keeps the human queue consistent when the decision was made outside it. Best effort: the case is a convenience. */
    private void closeCase(UUID caseId, boolean approved, String by) {
        if (caseId == null) return;
        try {
            cases.findById(caseId).ifPresent(c -> {
                if (c.getStatus() == ModerationStatus.IN_REVIEW || c.getStatus() == ModerationStatus.PENDING) {
                    c.setStatus(approved ? ModerationStatus.APPROVED : ModerationStatus.REJECTED);
                    c.setDecidedBy(by);
                    c.setDecidedAt(LocalDateTime.now());
                    cases.save(c);
                }
            });
        } catch (Exception e) {
            log.debug("[MOD-WF] could not close review case {}: {}", caseId, e.getMessage());
        }
    }

    private static Action parseAction(String raw) {
        try { return Action.valueOf(raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw new BadRequestException("action must be one of APPROVE, REJECT, RETRY.", "DECISION_ACTION_INVALID"); }
    }
}
