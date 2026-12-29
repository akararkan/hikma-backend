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

/** An author hides their stories from a person (no TTL). */
@Table("story_hidden_from")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryHiddenFrom {
    @PrimaryKeyColumn(name = "author_id", type = PrimaryKeyType.PARTITIONED) private UUID authorId;
    @PrimaryKeyColumn(name = "hidden_user_id", ordinal = 1, type = PrimaryKeyType.CLUSTERED) private UUID hiddenUserId;
    @Column("added_at") private Instant addedAt;
}
