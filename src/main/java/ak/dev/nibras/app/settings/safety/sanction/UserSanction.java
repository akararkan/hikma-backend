package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import lombok.*;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A sanction issued to a member by staff — the history behind the two
 * restriction columns on {@code users} (see {@link SanctionPolicy}).
 * Sanctions are never deleted; they end on their own ({@link #endsAt}) or are
 * lifted by staff ({@link #liftedAt}).
 */
@Table("user_sanctions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserSanction {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("type")
    private SanctionType type;

    @Column("reason")
    private String reason;

    /** The report that led to the sanction, if any. */
    @Column("report_id")
    private UUID reportId;

    @Column("issued_by")
    private UUID issuedBy;

    @Column("starts_at")
    private LocalDateTime startsAt;

    /** {@code null} for a warning (nothing to end) and a ban (never ends). */
    @Column("ends_at")
    private LocalDateTime endsAt;

    @Column("lifted_at")
    private LocalDateTime liftedAt;

    @Column("lifted_by")
    private UUID liftedBy;

    @Column("lift_reason")
    private String liftReason;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    /** In force at {@code now}: not lifted, started, not yet ended. A warning is never "in force". */
    public boolean inForce(LocalDateTime now) {
        if (type == SanctionType.WARNING || liftedAt != null) return false;
        if (startsAt != null && startsAt.isAfter(now)) return false;
        return endsAt == null || endsAt.isAfter(now);
    }

    @BeforeInsert
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        if (startsAt == null) startsAt = now;
        updatedAt = now;
    }

    @BeforeUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
