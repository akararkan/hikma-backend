package ak.dev.nibras.app.admin.activity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A break-glass authorization case (activity-engagement.md §3.1/§5): the
 * dual-control gate in front of per-user activity forensics. Opened by one
 * admin with a mandatory reason, approved by a DIFFERENT admin, time-boxed —
 * absent an OPEN case, the forensic reads 403. The default is no access.
 */
@Table("admin_breakglass_cases")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BreakGlassCase {

    public enum Status {PENDING_APPROVAL, OPEN, CLOSED, REJECTED}

    public enum CaseKind {LEGAL_HOLD, LAW_ENFORCEMENT, SAFETY_INVESTIGATION}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("target_user_id")
    private UUID targetUserId;

    @Column("kind")
    private CaseKind kind;

    @Column("reason")
    private String reason;

    /** External case/ticket reference (legal process id, report id, …). */
    @Column("case_ref")
    private String caseRef;

    @Column("opened_by")
    private UUID openedBy;

    @Column("approved_by")
    private UUID approvedBy;

    @Column("status")
    @Builder.Default
    private Status status = Status.PENDING_APPROVAL;

    @Column("opened_at")
    @InsertOnlyProperty
    private LocalDateTime openedAt;

    @Column("approved_at")
    private LocalDateTime approvedAt;

    /** Cases auto-expire — forensic access is never open-ended. */
    @Column("expires_at")
    private LocalDateTime expiresAt;

    @Column("closed_at")
    private LocalDateTime closedAt;

    @BeforeInsert
    void onCreate() {
        if (openedAt == null) openedAt = LocalDateTime.now();
        if (expiresAt == null) expiresAt = openedAt.plusDays(7);
    }

    public boolean isOpenNow() {
        return status == Status.OPEN
                && (expiresAt == null || expiresAt.isAfter(LocalDateTime.now()));
    }
}
