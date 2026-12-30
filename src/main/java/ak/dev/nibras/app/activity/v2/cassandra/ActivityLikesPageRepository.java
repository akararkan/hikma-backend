package ak.dev.nibras.app.activity.v2.cassandra;

import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Read-only keyset pages over the existing {@code reactions_by_user} table (the user's current likes). Writes stay in
 * {@code CassandraReactionService}. Clustering is {@code (created_at DESC, post_id ASC)}; ties break on {@code post_id}.
 */
@Repository
public interface ActivityLikesPageRepository extends CassandraRepository<ReactionByUserEntity, MapId> {

    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u AND created_at >= :from AND created_at < :to LIMIT :n")
    List<ReactionByUserEntity> pageDesc(@Param("u") UUID userId, @Param("from") Instant from,
                                        @Param("to") Instant to, @Param("n") int limit);

    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u AND created_at >= :from AND created_at < :to " +
           "ORDER BY created_at ASC LIMIT :n")
    List<ReactionByUserEntity> pageAsc(@Param("u") UUID userId, @Param("from") Instant from,
                                       @Param("to") Instant to, @Param("n") int limit);

    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u AND created_at = :at AND post_id > :id LIMIT :n")
    List<ReactionByUserEntity> tiesDesc(@Param("u") UUID userId, @Param("at") Instant at,
                                        @Param("id") UUID afterId, @Param("n") int limit);

    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u AND created_at = :at AND post_id < :id " +
           "ORDER BY created_at ASC, post_id DESC LIMIT :n")
    List<ReactionByUserEntity> tiesAsc(@Param("u") UUID userId, @Param("at") Instant at,
                                       @Param("id") UUID afterId, @Param("n") int limit);

    /** One like row by its full key (manage bulk remove of a like whose post is gone, when the client knows the like time). */
    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u AND created_at = :at AND post_id = :id")
    java.util.Optional<ReactionByUserEntity> findRow(@Param("u") UUID userId, @Param("at") Instant at, @Param("id") UUID postId);

    /** Newest rows, capped: the hub count, and the orphan scan on remove. */
    @Query("SELECT * FROM reactions_by_user WHERE user_id = :u LIMIT :n")
    List<ReactionByUserEntity> newest(@Param("u") UUID userId, @Param("n") int limit);
}
