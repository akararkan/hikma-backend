package ak.dev.nibras.app.post.story;

import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Cassandra access for {@link StoryReply}. */
@Repository
public interface StoryReplyRepository extends CassandraRepository<StoryReply, MapId> {
    @Query("SELECT * FROM story_replies_by_story WHERE story_id = :storyId")
    List<StoryReply> forStory(@Param("storyId") UUID storyId);
}
