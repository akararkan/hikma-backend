package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Transient;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * One submitted content unit moving through the moderation state machine —
 * {@code moderation_entities} in MODERATION_ROADMAP.md §9, named "case" here so
 * it does not read as a JPA entity for the content itself.
 *
 * <p>The case owns its own copy of the text ({@link ModerationCaseField}) rather
 * than pointing at the content row. That is deliberate: the review queue must
 * still render what was submitted after a hard delete, a Cassandra TTL expiry,
 * or an edit — none of which this table controls.</p>
 *
 * <p>{@code entityRef} is a String, not a UUID: posts and research use UUIDs but
 * chat messages are 64-bit snowflakes, and the same table has to hold both. It
 * mirrors {@code ModerationDecision.targetRef}, which made the same call.</p>
 */
@Table("moderation_cases")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationCase {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("entity_type")
    private ModeratedEntityType entityType;

    /** Natural id of the content unit — UUID string, snowflake, or a synthetic ref for ephemeral text. */
    @Column("entity_ref")
    private String entityRef;

    /** Threaded content: answer → question, reply → comment, comment → post (§5.4). */
    @Column("parent_ref")
    private String parentRef;

    @Column("author_id")
    private UUID authorId;

    @Column("status")
    @Builder.Default
    private ModerationStatus status = ModerationStatus.PENDING;

    @Column("submitted_at")
    @InsertOnlyProperty
    private LocalDateTime submittedAt;

    /** Past this instant with no verdict, the SLA sweeper applies the fallback policy (§5.6). */
    @Column("hold_deadline")
    private LocalDateTime holdDeadline;

    @Column("decided_at")
    private LocalDateTime decidedAt;

    /** {@code "system"} for an automated verdict, otherwise the admin's user id. */
    @Column("decided_by")
    private String decidedBy;

    @Column("model_version")
    private String modelVersion;

    /** Which label drove the verdict, so the queue can sort by what actually tripped. */
    @Column("max_label")
    private String maxLabel;

    @Column("max_score")
    @Builder.Default
    private Double maxScore = 0.0;

    /** Normalized blocklist term that matched, if any (§8.2). */
    @Column("blocklist_hit")
    private String blocklistHit;

    /** Machine-readable why: {@code BLOCKLIST}, {@code MODEL}, {@code SLA_BREACH}, {@code ADMIN}. */
    @Column("reason_code")
    private String reasonCode;

    /** Free-text reason on an admin override. */
    @Column("reason")
    private String reason;

    /** True when the hold window expired before an automated verdict (§5.6). */
    @Column("sla_breached")
    @Builder.Default
    private boolean slaBreached = false;

    /** Scoring attempts so far — lets the worker stop retrying a permanently failing case. */
    @Column("attempts")
    @Builder.Default
    private int attempts = 0;

    /** An edit re-enters moderation; the previous case for the same ref is superseded (§5.5). */
    @Column("revision")
    @Builder.Default
    private int revision = 1;

    /**
     * Set when the applier has actually published/hidden the underlying content.
     * A verdict recorded here but never applied would be an invisible failure, so
     * the sweeper re-drives cases that are decided but unapplied.
     */
    @Column("applied_at")
    private LocalDateTime appliedAt;

    @Column("apply_error")
    private String applyError;

    /**
     * When the author was last told about this case's outcome.
     *
     * <p>Needed because {@code IN_REVIEW} is not a terminal state, so it never
     * stamps {@link #appliedAt} — without this, every re-drive (an admin hitting
     * rescore, a sweeper pass) would send the author another "your content is
     * being reviewed" notification for the same case.</p>
     */
    @Column("notified_at")
    private LocalDateTime notifiedAt;

    /**
     * The submitted text fields. They live in their own table and are loaded on
     * demand ({@code ModerationCaseStore.findWithFields}); {@code null} means
     * "not loaded", and reading them in that state is a programming error —
     * silently seeing an empty list would let a verdict roll-up wipe the scores.
     */
    @Transient
    @Builder.Default
    private List<ModerationCaseField> fields = new ArrayList<>();

    public List<ModerationCaseField> getFields() {
        if (fields == null) {
            throw new IllegalStateException(
                    "ModerationCase " + id + ": fields are not loaded — use ModerationCaseStore.findWithFields");
        }
        return fields;
    }

    public boolean fieldsLoaded() {
        return fields != null;
    }

    /** Called for every case read from the database: its fields are not part of the row. */
    public void markFieldsUnloaded() {
        this.fields = null;
    }

    @BeforeInsert
    void onCreate() {
        if (submittedAt == null) submittedAt = LocalDateTime.now();
        if (holdDeadline == null) holdDeadline = submittedAt.plusSeconds(30);
    }

    public void addField(ModerationCaseField field) {
        field.setModerationCaseId(id);
        getFields().add(field);
    }

    /** True when a verdict exists but the content has not been flipped yet. */
    public boolean awaitingApply() {
        return status.terminal() && appliedAt == null;
    }
}
