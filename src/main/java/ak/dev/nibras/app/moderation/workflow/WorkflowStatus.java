package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.moderation.safety.MediaModerationStore;

import java.util.EnumSet;
import java.util.Set;

/**
 * The spec's status machine:
 *
 * <pre>
 *   PENDING_SCAN ──► SCANNING ──► APPROVED
 *        ▲              │ ├─────► REVIEW ──► APPROVED | REJECTED   (moderator)
 *        │              │ ├─────► REJECTED ─► APPROVED             (appeal overturned / admin override)
 *        │              │ └─────► SCAN_FAILED ─► PENDING_SCAN      (retry) | APPROVED | REJECTED (manual fallback)
 *        └── retry ◄────┘
 * </pre>
 *
 * Everything except APPROVED is private. {@link #gate()} maps each status to the proxy-level hold state that
 * {@code media_moderation.state} already carries, so the media proxy needs no knowledge of the workflow.
 */
public enum WorkflowStatus {
    PENDING_SCAN, SCANNING, APPROVED, REVIEW, REJECTED, SCAN_FAILED;

    /** The proxy-level hold state ({@code media_moderation.state}) matching this status. */
    public String gate() {
        return switch (this) {
            case APPROVED -> MediaModerationStore.APPROVED;
            case REVIEW -> MediaModerationStore.HELD;
            case REJECTED -> MediaModerationStore.REJECTED;
            case PENDING_SCAN, SCANNING, SCAN_FAILED -> MediaModerationStore.PENDING;
        };
    }

    public boolean isPublic() { return this == APPROVED; }

    public boolean terminalForScan() { return this == APPROVED || this == REJECTED; }

    private static final Set<WorkflowStatus> FROM_PENDING = EnumSet.of(SCANNING, APPROVED, REVIEW, REJECTED, SCAN_FAILED);

    /** Whether {@code this → next} is a legal transition. Same-status "transitions" are not transitions. */
    public boolean canMoveTo(WorkflowStatus next) {
        if (next == this) return false;
        return switch (this) {
            case PENDING_SCAN -> FROM_PENDING.contains(next);
            case SCANNING -> true;                                       // any outcome, or back to PENDING_SCAN for a retry
            case SCAN_FAILED -> next == PENDING_SCAN || next == SCANNING || next == APPROVED || next == REJECTED || next == REVIEW;
            case REVIEW -> next == APPROVED || next == REJECTED || next == PENDING_SCAN;
            case REJECTED -> next == APPROVED || next == PENDING_SCAN;   // appeal overturned / override / rescan
            case APPROVED -> next == REJECTED || next == REVIEW || next == PENDING_SCAN;   // post-publication takedown / re-check
        };
    }

    public static WorkflowStatus parse(String s) {
        if (s == null) return null;
        try { return valueOf(s.trim().toUpperCase(java.util.Locale.ROOT)); } catch (IllegalArgumentException e) { return null; }
    }

    /** Status of a row that predates the workflow, derived from its hold state. */
    public static WorkflowStatus fromGate(String state) {
        if (state == null) return PENDING_SCAN;
        return switch (state) {
            case MediaModerationStore.APPROVED -> APPROVED;
            case MediaModerationStore.HELD -> REVIEW;
            case MediaModerationStore.REJECTED -> REJECTED;
            default -> PENDING_SCAN;
        };
    }
}
