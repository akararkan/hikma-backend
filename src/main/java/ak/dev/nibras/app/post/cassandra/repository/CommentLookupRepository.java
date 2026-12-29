package ak.dev.nibras.app.post.cassandra.repository;

import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface CommentLookupRepository extends CassandraRepository<CommentLookupEntity, UUID> {

    /** Text moderation v2: set or clear (null) the "limited" flag of the point-read row. */
    @org.springframework.data.cassandra.repository.Query("UPDATE comment_lookup SET limited = :limited WHERE comment_id = :id")
    void setLimited(@org.springframework.data.repository.query.Param("id") UUID id, @org.springframework.data.repository.query.Param("limited") Boolean limited);

    /** Text moderation v2: hide or release a comment or reply that a late check acted on. */
    @org.springframework.data.cassandra.repository.Query("UPDATE comment_lookup SET moderation_status = :status WHERE comment_id = :id")
    void setModerationStatus(@org.springframework.data.repository.query.Param("id") UUID id, @org.springframework.data.repository.query.Param("status") String status);
}
