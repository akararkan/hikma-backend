package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.moderation.enums.ModelVersionStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One trained artifact in the model registry — {@code model_versions} in
 * MODERATION_ROADMAP.md §9/§12.4.
 *
 * <p>Spring Boot owns this table; the training container only writes weights to
 * the shared volume and reports metrics back. Rollback therefore never depends
 * on re-running training — every artifact stays on disk and any {@code RETIRED}
 * row can be re-promoted (§12.4).</p>
 */
@Table("moderation_model_versions")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationModelVersion {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    /** {@code v1}, {@code v2}, … — the artifact directory name in the shared volume. */
    @Column("version")
    private String version;

    @Column("status")
    @Builder.Default
    private ModelVersionStatus status = ModelVersionStatus.TRAINING;

    /** Training-service job id, used to poll while the run is in flight. */
    @Column("job_id")
    private String jobId;

    /** Version or Hugging Face checkpoint this run started from. */
    @Column("base_checkpoint")
    private String baseCheckpoint;

    @Column("training_examples_count")
    @Builder.Default
    private int trainingExamplesCount = 0;

    @Column("validation_count")
    @Builder.Default
    private int validationCount = 0;

    /** Per-label precision/recall/F1 on the held-out split, as returned by the trainer. */
    @Column("eval_metrics")
    private String evalMetricsJson;

    /** Golden-set regression summary (§17) — pass/fail counts plus failing cases. */
    @Column("golden_report")
    private String goldenReportJson;

    @Column("macro_f1")
    private Double macroF1;

    /** Result of the §12.4 promotion gate, evaluated against the active version. */
    @Column("gate_passed")
    private Boolean gatePassed;

    @Column("gate_detail")
    private String gateDetail;

    @Column("artifact_path")
    private String artifactPath;

    @Column("notes")
    private String notes;

    @Column("error")
    private String error;

    @Column("requested_by")
    private UUID requestedBy;

    @Column("trained_at")
    @InsertOnlyProperty
    private LocalDateTime trainedAt;

    @Column("completed_at")
    private LocalDateTime completedAt;

    @Column("promoted_at")
    private LocalDateTime promotedAt;

    @Column("promoted_by")
    private UUID promotedBy;

    @BeforeInsert
    void onCreate() {
        if (trainedAt == null) trainedAt = LocalDateTime.now();
    }
}
