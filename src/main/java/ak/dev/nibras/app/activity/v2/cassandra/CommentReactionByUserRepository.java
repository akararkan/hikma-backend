package ak.dev.nibras.app.activity.v2.cassandra;

import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Keyset pages over {@code comment_reactions_by_user}: clustering {@code (created_at DESC, comment_id ASC)}; ties break
 * on {@code comment_id}. Writes come from {@code CassandraReactionService} (and the backfill), next to the existing write.
 */
@Repository
public interface CommentReactionByUserRepository extends CassandraRepository<CommentReactionByUserEntity, MapId> {

    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u AND created_at >= :from AND created_at < :to LIMIT :n")
    List<CommentReactionByUserEntity> pageDesc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u AND created_at >= :from AND created_at < :to " +
           "ORDER BY created_at ASC LIMIT :n")
    List<CommentReactionByUserEntity> pageAsc(@Param("u") UUID u, @Param("from") Instant from, @Param("to") Instant to, @Param("n") int n);

    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u AND created_at = :at AND comment_id > :id LIMIT :n")
    List<CommentReactionByUserEntity> tiesDesc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u AND created_at = :at AND comment_id < :id " +
           "ORDER BY created_at ASC, comment_id DESC LIMIT :n")
    List<CommentReactionByUserEntity> tiesAsc(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id, @Param("n") int n);

    /** Newest rows, capped: the tab count, and the fallback scan when a like's time is not known. */
    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u LIMIT :n")
    List<CommentReactionByUserEntity> newest(@Param("u") UUID u, @Param("n") int n);

    @Query("SELECT * FROM comment_reactions_by_user WHERE user_id = :u AND created_at = :at AND comment_id = :id")
    Optional<CommentReactionByUserEntity> findRow(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id);

    @Query("DELETE FROM comment_reactions_by_user WHERE user_id = :u AND created_at = :at AND comment_id = :id")
    void deleteRow(@Param("u") UUID u, @Param("at") Instant at, @Param("id") UUID id);

    /** Account erasure: the whole partition. */
    @Query("DELETE FROM comment_reactions_by_user WHERE user_id = :u")
    void deletePartition(@Param("u") UUID u);
}
