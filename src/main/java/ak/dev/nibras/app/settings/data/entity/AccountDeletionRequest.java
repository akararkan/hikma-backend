package ak.dev.nibras.app.settings.data.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.data.enums.DeletionStatus;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A pending account deletion (spec §16). On request the account is made
 * invisible immediately (the owning user's {@code deletedAt} is set and all
 * sessions are revoked); this row only tracks the 30-day grace window, which
 * exists purely for recovery. The scheduled purge acts on rows whose
 * {@code purgeAfter} has passed.
 */
@Table("account_deletion_requests")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AccountDeletionRequest {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("status")
    @Builder.Default
    private DeletionStatus status = DeletionStatus.PENDING_DELETION;

    @Column("requested_at")
    @InsertOnlyProperty
    private LocalDateTime requestedAt;

    @Column("purge_after")
    private LocalDateTime purgeAfter;

    @Column("resolved_at")
    private LocalDateTime resolvedAt;

    @BeforeInsert
    void onCreate() {
        if (requestedAt == null) requestedAt = LocalDateTime.now();
        if (purgeAfter == null) purgeAfter = requestedAt.plusDays(30);
    }
}
