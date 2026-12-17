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

/** One alert-rule firing — the Alerts panel feed (logs-audit.md §6.2, A9). */
@Table("log_alert_firings")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LogAlertFiring {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("rule_id")
    private UUID ruleId;

    @Column("rule_kind")
    private String ruleKind;

    @Column("severity")
    private String severity;

    /** What fired: subject (user id, ip, group key) + observed vs threshold. */
    @Column("detail")
    private String detail;

    /** Dedup key so one condition doesn't refire every sweep tick. */
    @Column("dedup_key")
    private String dedupKey;

    @Column("fired_at")
    @InsertOnlyProperty
    private LocalDateTime firedAt;

    @BeforeInsert
    void onCreate() {
        if (firedAt == null) firedAt = LocalDateTime.now();
    }
}
