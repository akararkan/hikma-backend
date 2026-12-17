package ak.dev.nibras.app.settings.safety.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A moderation strike against a user (spec §18). Strikes accumulate with decay
 * (they expire after 90 days) and thresholds drive automated restrictions. Each
 * strike stores the linked report id so an appeal can be reviewed against real
 * evidence.
 */
@Table("user_strikes")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserStrike {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** The report that produced this strike, if any. */
    @Column("report_id")
    private UUID reportId;

    @Column("reason")
    private String reason;

    @Column("issued_at")
    @InsertOnlyProperty
    private LocalDateTime issuedAt;

    /** Decay point — {@code issuedAt + 90 days}. */
    @Column("expires_at")
    private LocalDateTime expiresAt;

    @BeforeInsert
    void onCreate() {
        if (issuedAt == null) issuedAt = LocalDateTime.now();
        if (expiresAt == null) expiresAt = issuedAt.plusDays(90);
    }

    public boolean isActive() {
        return expiresAt != null && expiresAt.isAfter(LocalDateTime.now());
    }
}
