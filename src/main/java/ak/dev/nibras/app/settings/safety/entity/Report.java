package ak.dev.nibras.app.settings.safety.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.safety.enums.ReportReason;
import ak.dev.nibras.app.settings.safety.enums.ReportState;
import ak.dev.nibras.app.settings.safety.enums.ReportTargetType;
import ak.dev.nibras.app.settings.safety.enums.Resolution;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A user report moving through the moderation state machine (spec §18).
 *
 * <p>{@code groupKey = targetId + ":" + reason} exists so duplicate reports
 * against the same target/reason group into one moderator queue item, and so a
 * single reporter cannot spam-create the same report repeatedly.</p>
 */
@Table("reports")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Report {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("reporter_id")
    private UUID reporterId;

    @Column("target_type")
    private ReportTargetType targetType;

    /** Nullable since the MESSAGE-target fix: chat ids are Snowflakes, not UUIDs. */
    @Column("target_id")
    private UUID targetId;

    /**
     * String target reference for non-UUID targets (chat message Snowflakes).
     * Exactly one of {@code targetId}/{@code targetRef} is set.
     */
    @Column("target_ref")
    private String targetRef;

    @Column("reason")
    private ReportReason reason;

    @Column("details")
    private String details;

    @Column("state")
    @Builder.Default
    private ReportState state = ReportState.SUBMITTED;

    /** The target's private moderation record — never surfaced to the reporter. */
    @Column("resolution")
    @Builder.Default
    private Resolution resolution = Resolution.NONE;

    /** {@code targetId:reason} — dedup / grouping key. */
    @Column("group_key")
    private String groupKey;

    // ── Reviewer attribution (admin build — safety-reports.md §4) ─────────

    @Column("triaged_by")
    private UUID triagedBy;

    @Column("triaged_at")
    private LocalDateTime triagedAt;

    @Column("actioned_by")
    private UUID actionedBy;

    @Column("acted_at")
    private LocalDateTime actedAt;

    @Column("moderator_note")
    private String moderatorNote;

    /** Where the report came from: {@code APP} (signed in) or {@code PUBLIC_FORM} (the guest web form; then {@code reporterId} is null). */
    @Column("source")
    @Builder.Default
    private String source = "APP";

    /** Public form only: the e-mail the sender chose to leave (well-formed, control characters removed). Never logged. */
    @Column("contact_email")
    private String contactEmail;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    /** The effective target reference — UUID form or the string ref. */
    public String targetRefOrId() {
        return targetId != null ? targetId.toString() : targetRef;
    }

    @BeforeInsert
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @BeforeUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
