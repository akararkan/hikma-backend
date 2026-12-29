package ak.dev.nibras.app.activity.v2.cassandra;

import lombok.*;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * The point read behind {@link ActivityViewByUserEntity}: where the item's time row currently sits, and its totals.
 * It is the source of truth. A time row whose {@code last_viewed_at} differs from this row's is stale and never listed.
 */
@Table("activity_view_state")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder(toBuilder = true)
public class ActivityViewStateEntity {

    @PrimaryKeyColumn(name = "user_id", type = PrimaryKeyType.PARTITIONED)
    private UUID userId;

    @PrimaryKeyColumn(name = "content_type", ordinal = 1, type = PrimaryKeyType.CLUSTERED)
    private String contentType;

    @PrimaryKeyColumn(name = "content_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
    private UUID contentId;

    @Column("last_viewed_at")  private Instant lastViewedAt;
    @Column("view_count")      private Integer viewCount;
    @Column("watch_ms")        private Long    watchMs;
    @Column("duration_ms")     private Long    durationMs;
    @Column("completed")       private Boolean completed;
    @Column("first_viewed_at") private Instant firstViewedAt;
}
