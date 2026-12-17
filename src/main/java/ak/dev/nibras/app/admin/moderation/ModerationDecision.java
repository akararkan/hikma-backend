package ak.dev.nibras.app.admin.moderation;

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
 * One row per admin moderation verdict — who did what to which target and why
 * (content-moderation.md §3 "decision log"). The takedowns/day source of
 * truth; {@code target_ref} is a string so non-UUID targets (chat Snowflakes)
 * fit too. Rows are never deleted.
 */
@Table("moderation_decisions")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationDecision {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("target_type")
    private String targetType;

    @Column("target_ref")
    private String targetRef;

    /** The blueprint audit action, e.g. {@code ADMIN_POST_REMOVE}. */
    @Column("action")
    private String action;

    @Column("reason")
    private String reason;

    @Column("report_id")
    private UUID reportId;

    @Column("actor_id")
    private UUID actorId;

    /** Free-form context snapshot, e.g. "useCount=3200" for a sound takedown. */
    @Column("metadata")
    private String metadata;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
