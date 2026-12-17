package ak.dev.nibras.app.admin.analytics;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Activation-funnel milestones per user (analytics-kpis.md §4.3/§6.4
 * {@code user_first_events}): written incrementally on-event, each column set
 * exactly once. Powers registered → active → profile → follow → content.
 */
@Table("user_first_events")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserFirstEvents {

    @Id
    @Column("user_id")
    private UUID userId;

    @Column("first_seen")
    private LocalDateTime firstSeen;

    @Column("profile_completed_at")
    private LocalDateTime profileCompletedAt;

    @Column("first_follow_at")
    private LocalDateTime firstFollowAt;

    @Column("first_content_at")
    private LocalDateTime firstContentAt;
}
