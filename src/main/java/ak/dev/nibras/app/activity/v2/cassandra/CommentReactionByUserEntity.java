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
 * Your activity, manage tabs (docs/activity-manage/): "the comments I liked, by the time I liked them". The twin of
 * {@code reactions_by_user} for comment likes; {@code comment_reactions_by_comment} (keyed by comment) cannot answer it.
 * {@code created_at} is the like time, equal to the {@code created_at} of the {@code comment_reactions_by_comment} row.
 */
@Table("comment_reactions_by_user")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder(toBuilder = true)
public class CommentReactionByUserEntity {

    @PrimaryKeyColumn(name = "user_id", type = PrimaryKeyType.PARTITIONED)
    private UUID userId;

    @PrimaryKeyColumn(name = "created_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                      ordering = Ordering.DESCENDING)
    private Instant createdAt;

    @PrimaryKeyColumn(name = "comment_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
    private UUID commentId;

    @Column("post_id") private UUID postId;
}
