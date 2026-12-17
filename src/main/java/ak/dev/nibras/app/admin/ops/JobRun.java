package ak.dev.nibras.app.admin.ops;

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
 * The {@code job_runs} ledger (operations.md §4.4): before this, no job
 * persisted any run record — "did last night's purge run?" was unanswerable
 * without console access. One row per business-job execution (SSE heartbeat
 * sweeps are deliberately excluded — they'd be noise).
 */
@Table("job_runs")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class JobRun {

    public enum Outcome {RUNNING, SUCCESS, FAILED, PARTIAL, SKIPPED}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("job_name")
    private String jobName;

    @Column("started_at")
    @InsertOnlyProperty
    private LocalDateTime startedAt;

    @Column("finished_at")
    private LocalDateTime finishedAt;

    @Column("duration_ms")
    private Long durationMs;

    @Column("outcome")
    @Builder.Default
    private Outcome outcome = Outcome.RUNNING;

    @Column("items_processed")
    private Integer itemsProcessed;

    @Column("items_failed")
    private Integer itemsFailed;

    @Column("error")
    private String error;

    @Column("host")
    private String host;

    /** Admin id when manually triggered; null for scheduled runs. */
    @Column("triggered_by")
    private UUID triggeredBy;

    @BeforeInsert
    void onCreate() {
        if (startedAt == null) startedAt = LocalDateTime.now();
    }
}
