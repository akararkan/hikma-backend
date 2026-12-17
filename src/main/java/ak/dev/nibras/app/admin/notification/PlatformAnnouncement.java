package ak.dev.nibras.app.admin.notification;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.user.enums.Role;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A platform announcement run (notifications-email.md §4) — the send history
 * behind the composer, with reach accounting. The rows are the audit trail of
 * the single most abusable tool in the dashboard.
 */
@Table("platform_announcements")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlatformAnnouncement {

    public enum Status {SCHEDULED, SENDING, SENT, FAILED, CANCELLED}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("title")
    private String title;

    @Column("body")
    private String body;

    /** Audience narrowing: null = every active user. */
    @Column("audience_role")
    private Role audienceRole;

    /** Audience narrowing: only users active within the last N days. */
    @Column("active_since_days")
    private Integer activeSinceDays;

    /** Audience narrowing: only users whose preferredLanguage matches. */
    @Column("audience_language")
    private ak.dev.nibras.app.common.enums.Language audienceLanguage;

    /** Non-null → held as SCHEDULED until the minute sweep fires it. */
    @Column("scheduled_at")
    private LocalDateTime scheduledAt;

    @Column("status")
    @Builder.Default
    private Status status = Status.SENDING;

    @Column("targeted_count")
    private long targetedCount;

    @Column("delivered_count")
    private long deliveredCount;

    @Column("created_by")
    private UUID createdBy;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("completed_at")
    private LocalDateTime completedAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
