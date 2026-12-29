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

/** Cassandra access for {@link StorySeen}. */
@Repository
public interface StorySeenRepository extends CassandraRepository<StorySeen, MapId> {
    /** Everything the viewer has seen (one partition). */
    @Query("SELECT * FROM story_seen_by_viewer WHERE viewer_id = :viewerId")
    List<StorySeen> forViewer(@Param("viewerId") UUID viewerId);

    @Query("SELECT * FROM story_seen_by_viewer WHERE viewer_id = :viewerId AND story_id = :storyId")
    Optional<StorySeen> find(@Param("viewerId") UUID viewerId, @Param("storyId") UUID storyId);

    /** The ids of everything the viewer has seen. (A bare UUID column cannot be a query result in Spring Data Cassandra, hence the entity.) */
    default List<UUID> seenIds(UUID viewerId) {
        return forViewer(viewerId).stream().map(StorySeen::getStoryId).toList();
    }
}
