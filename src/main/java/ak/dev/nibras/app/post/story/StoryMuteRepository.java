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

/** Cassandra access for {@link StoryMute}. */
@Repository
public interface StoryMuteRepository extends CassandraRepository<StoryMute, MapId> {
    @Query("SELECT * FROM story_mutes WHERE viewer_id = :viewerId")
    List<StoryMute> forViewer(@Param("viewerId") UUID viewerId);

    @Query("DELETE FROM story_mutes WHERE viewer_id = :viewerId AND author_id = :authorId")
    void remove(@Param("viewerId") UUID viewerId, @Param("authorId") UUID authorId);
}
