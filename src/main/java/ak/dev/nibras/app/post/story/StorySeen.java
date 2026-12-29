package ak.dev.nibras.app.post.story;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/** Which stories a viewer has seen: one partition per viewer, read whole when the tray is built (TTL: the story's remaining life plus an hour). */
@Table("story_seen_by_viewer")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StorySeen {
    @PrimaryKeyColumn(name = "viewer_id", type = PrimaryKeyType.PARTITIONED) private UUID viewerId;
    @PrimaryKeyColumn(name = "story_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED) private UUID storyId;
    @Column("author_id") private UUID authorId;
    @Column("seen_at") private Instant seenAt;
}
