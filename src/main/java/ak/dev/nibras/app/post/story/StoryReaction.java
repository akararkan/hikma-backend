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

/** One reaction per viewer per story. */
@Table("story_reactions")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryReaction {
    @PrimaryKeyColumn(name = "story_id", type = PrimaryKeyType.PARTITIONED) private UUID storyId;
    @PrimaryKeyColumn(name = "user_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED) private UUID userId;
    @Column("reaction") private String reaction;
    @Column("reacted_at") private Instant reactedAt;
}
