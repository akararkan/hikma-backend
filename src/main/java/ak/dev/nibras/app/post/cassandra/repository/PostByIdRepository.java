package ak.dev.nibras.app.post.cassandra.repository;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface PostByIdRepository extends CassandraRepository<PostByIdEntity, UUID> {

    /** Text moderation v2: set or clear (null) the "limited" flag of a post caption without rewriting the row. */
    @Query("UPDATE posts_by_id SET limited = :limited WHERE id = :id")
    void setLimited(@Param("id") UUID id, @Param("limited") Boolean limited);

    /** Text moderation v2: the status of a post that a late check hid, or restored (see the rescan effect). */
    @Query("UPDATE posts_by_id SET status = :status WHERE id = :id")
    void setStatus(@Param("id") UUID id, @Param("status") String status);
}
