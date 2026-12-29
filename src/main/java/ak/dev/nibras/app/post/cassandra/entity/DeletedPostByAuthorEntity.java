package ak.dev.nibras.app.post.cassandra.entity;

import lombok.*;
import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * "Recently deleted" index: one row per soft-deleted post, in the owner's partition, newest deletion first. It holds NO
 * text (the list answers type, thumbnail and dates only). Created by {@code PostActionsSchemaInitializer}.
 */
@Table("posts_deleted_by_author")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class DeletedPostByAuthorEntity {

    @PrimaryKeyColumn(name = "author_id", type = PrimaryKeyType.PARTITIONED)
    private UUID authorId;

    @PrimaryKeyColumn(name = "deleted_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED, ordering = Ordering.DESCENDING)
    private Instant deletedAt;

    @PrimaryKeyColumn(name = "post_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED, ordering = Ordering.DESCENDING)
    private UUID postId;

    @Column("post_type")     private String  postType;
    @Column("thumbnail_url") private String  thumbnailUrl;
    @Column("purge_after")   private Instant purgeAfter;
}
