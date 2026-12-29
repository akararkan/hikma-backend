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

/** The tray index: authors that have at least one active story, bucketed by author id (TTL: the author's longest-living story). */
@Table("story_active_authors")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryActiveAuthor {
    @PrimaryKeyColumn(name = "bucket", type = PrimaryKeyType.PARTITIONED) private int bucket;
    @PrimaryKeyColumn(name = "author_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED) private UUID authorId;
    @Column("latest_at") private Instant latestAt;
}
