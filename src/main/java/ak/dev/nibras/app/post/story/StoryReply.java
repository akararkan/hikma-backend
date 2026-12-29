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

/** Replies sent to a story (the message itself lives in chat). */
@Table("story_replies_by_story")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryReply {
    @PrimaryKeyColumn(name = "story_id", type = PrimaryKeyType.PARTITIONED) private UUID storyId;
    @PrimaryKeyColumn(name = "replied_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED, ordering = Ordering.DESCENDING) private Instant repliedAt;
    @PrimaryKeyColumn(name = "user_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED) private UUID userId;
    @Column("message_id") private Long messageId;
}
