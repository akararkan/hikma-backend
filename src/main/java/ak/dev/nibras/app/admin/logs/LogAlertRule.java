package ak.dev.nibras.app.admin.logs;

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
 * A log alert rule (logs-audit.md §6.2): each row parameterizes one of the
 * built-in rule kinds the 5-minute sweep can actually evaluate from live
 * stores today. Threshold/window are editable; the kind's data source is
 * fixed in {@link LogAlertSweepJob}.
 */
@Table("log_alert_rules")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LogAlertRule {

    /** The evaluable rule kinds — each maps to a concrete query in the sweep. */
    public enum RuleKind {
        FAILED_LOGIN_PER_ACCOUNT,   // ≥ threshold FAILED login_events / window for one user
        FAILED_LOGIN_PER_IP,        // ≥ threshold FAILED login_events / window from one IP
        REPORT_PILE_ON,             // ≥ threshold reports on one group_key / window
        DLQ_ARRIVALS,               // ≥ threshold parked dead letters / window
        OTP_ABUSE,                  // ≥ threshold OTP challenges / window (volume proxy)
        PURGE_JOB_SILENCE           // no SUCCESS account-purge job_runs row within window
    }

    public enum Severity {INFO, MEDIUM, HIGH}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("kind")
    private RuleKind kind;

    @Column("name")
    private String name;

    @Column("threshold")
    private long threshold;

    @Column("window_minutes")
    private int windowMinutes;

    @Column("severity")
    @Builder.Default
    private Severity severity = Severity.MEDIUM;

    @Column("enabled")
    @Builder.Default
    private boolean enabled = true;

    @Column("created_by")
    private UUID createdBy;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
