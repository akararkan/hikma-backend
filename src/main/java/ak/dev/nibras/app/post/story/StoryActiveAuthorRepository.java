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

/** Cassandra access for {@link StoryActiveAuthor}. */
@Repository
public interface StoryActiveAuthorRepository extends CassandraRepository<StoryActiveAuthor, MapId> {
    @Query("SELECT * FROM story_active_authors WHERE bucket IN :buckets")
    List<StoryActiveAuthor> inBuckets(@Param("buckets") Collection<Integer> buckets);

    @Query("DELETE FROM story_active_authors WHERE bucket = :bucket AND author_id = :authorId")
    void remove(@Param("bucket") int bucket, @Param("authorId") UUID authorId);
}
