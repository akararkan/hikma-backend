package ak.dev.nibras.app.activity.v2.cassandra;

import lombok.*;
import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Your Activity v2 (docs/activity/ACTIVITY_API.md, "New storage"): the time-ordered view of a user's watch history.
 * One row per (content_type, content_id), positioned at its latest view. A repeat view moves the row (the old time row
 * is deleted, see {@link ActivityViewStateEntity}). The counters are mirrored here so a page is one partition read.
 */
@Table("activity_views_by_user")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder(toBuilder = true)
public class ActivityViewByUserEntity {

    @PrimaryKeyColumn(name = "user_id", type = PrimaryKeyType.PARTITIONED)
    private UUID userId;

    @PrimaryKeyColumn(name = "last_viewed_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                      ordering = Ordering.DESCENDING)
    private Instant lastViewedAt;

    @PrimaryKeyColumn(name = "content_type", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
    private String contentType;

    @PrimaryKeyColumn(name = "content_id", ordinal = 3, type = PrimaryKeyType.CLUSTERED)
    private UUID contentId;

    @Column("view_count")      private Integer viewCount;
    @Column("watch_ms")        private Long    watchMs;
    @Column("duration_ms")     private Long    durationMs;
    @Column("completed")       private Boolean completed;
    @Column("first_viewed_at") private Instant firstViewedAt;
}
