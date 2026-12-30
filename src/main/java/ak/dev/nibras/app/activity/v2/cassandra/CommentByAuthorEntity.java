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
 * Your activity, manage tabs (docs/activity-manage/): "my comments and replies, newest first". One row per comment or
 * reply, in its author's partition, written by {@code CassandraCommentService} in the same call that writes the comment
 * and removed in the same call that deletes it. No text is stored: the text is read live from the comment row, so an
 * edit needs no second write and a deleted comment cannot leak through this table.
 *
 * <p>Rows of replies that a deleted top-level comment took with it cannot be cleaned where they are written (they live
 * in other people's partitions); the list drops them at read time (their {@code comment_lookup} row or live row is gone)
 * and deletes them, so the table repairs itself.</p>
 */
@Table("comments_by_author")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder(toBuilder = true)
public class CommentByAuthorEntity {

    @PrimaryKeyColumn(name = "author_id", type = PrimaryKeyType.PARTITIONED)
    private UUID authorId;

    @PrimaryKeyColumn(name = "created_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                      ordering = Ordering.DESCENDING)
    private Instant createdAt;

    @PrimaryKeyColumn(name = "comment_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
    private UUID commentId;

    @Column("post_id")   private UUID    postId;
    /** The top-level comment a reply sits under; null for a top-level comment. */
    @Column("parent_id") private UUID    parentId;
    @Column("is_reply")  private Boolean reply;
}
