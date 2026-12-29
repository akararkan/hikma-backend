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

/** A viewer muted an author's stories (no TTL: a mute lasts until undone). */
@Table("story_mutes")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryMute {
    @PrimaryKeyColumn(name = "viewer_id", type = PrimaryKeyType.PARTITIONED) private UUID viewerId;
    @PrimaryKeyColumn(name = "author_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED) private UUID authorId;
    @Column("muted_at") private Instant mutedAt;
}
