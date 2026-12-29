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

/** Cassandra access for {@link StoryReaction}. */
@Repository
public interface StoryReactionRepository extends CassandraRepository<StoryReaction, MapId> {
    @Query("SELECT * FROM story_reactions WHERE story_id = :storyId")
    List<StoryReaction> forStory(@Param("storyId") UUID storyId);

    @Query("SELECT * FROM story_reactions WHERE story_id IN :storyIds AND user_id = :userId")
    List<StoryReaction> mine(@Param("storyIds") Collection<UUID> storyIds, @Param("userId") UUID userId);

    @Query("DELETE FROM story_reactions WHERE story_id = :storyId AND user_id = :userId")
    void remove(@Param("storyId") UUID storyId, @Param("userId") UUID userId);
}
