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

/** Cassandra access for {@link StoryHiddenFrom}. */
@Repository
public interface StoryHiddenFromRepository extends CassandraRepository<StoryHiddenFrom, MapId> {
    @Query("SELECT * FROM story_hidden_from WHERE author_id = :authorId")
    List<StoryHiddenFrom> forAuthor(@Param("authorId") UUID authorId);

    /** Authors, among {@code authorIds}, that hide their stories from {@code userId} (one round trip). */
    @Query("SELECT * FROM story_hidden_from WHERE author_id IN :authorIds AND hidden_user_id = :userId")
    List<StoryHiddenFrom> amongAuthors(@Param("authorIds") Collection<UUID> authorIds, @Param("userId") UUID userId);

    @Query("SELECT * FROM story_hidden_from WHERE author_id = :authorId AND hidden_user_id = :userId")
    Optional<StoryHiddenFrom> find(@Param("authorId") UUID authorId, @Param("userId") UUID userId);

    @Query("DELETE FROM story_hidden_from WHERE author_id = :authorId AND hidden_user_id = :userId")
    void remove(@Param("authorId") UUID authorId, @Param("userId") UUID userId);
}
