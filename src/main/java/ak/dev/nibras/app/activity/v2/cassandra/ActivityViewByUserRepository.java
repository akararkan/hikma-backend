package ak.dev.nibras.app.activity.v2.cassandra;

import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Pages of {@code activity_views_by_user}. One partition per user, so every query is a single-partition slice.
 * The content-type restriction after a time range needs {@code ALLOW FILTERING}; it stays inside the user's partition.
 * {@code from} is inclusive and {@code to} exclusive, as in the API.
 */
@Repository
public interface ActivityViewByUserRepository extends CassandraRepository<ActivityViewByUserEntity, MapId> {

    @Query("SELECT * FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at >= :from " +
           "AND last_viewed_at < :to AND content_type = :t LIMIT :n ALLOW FILTERING")
    List<ActivityViewByUserEntity> pageDesc(@Param("u") UUID userId, @Param("t") String contentType,
                                            @Param("from") Instant from, @Param("to") Instant to, @Param("n") int limit);

    @Query("SELECT * FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at >= :from " +
           "AND last_viewed_at < :to AND content_type = :t ORDER BY last_viewed_at ASC LIMIT :n ALLOW FILTERING")
    List<ActivityViewByUserEntity> pageAsc(@Param("u") UUID userId, @Param("t") String contentType,
                                           @Param("from") Instant from, @Param("to") Instant to, @Param("n") int limit);

    /** Rows in the same millisecond as the cursor, after its id in the newest-first order. */
    @Query("SELECT * FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at = :at " +
           "AND content_type = :t AND content_id > :id LIMIT :n")
    List<ActivityViewByUserEntity> tiesDesc(@Param("u") UUID userId, @Param("t") String contentType,
                                            @Param("at") Instant at, @Param("id") UUID afterId, @Param("n") int limit);

    /** Rows in the same millisecond as the cursor, after its id in the oldest-first order (the exact mirror). */
    @Query("SELECT * FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at = :at " +
           "AND content_type = :t AND content_id < :id " +
           "ORDER BY last_viewed_at ASC, content_type DESC, content_id DESC LIMIT :n")
    List<ActivityViewByUserEntity> tiesAsc(@Param("u") UUID userId, @Param("t") String contentType,
                                           @Param("at") Instant at, @Param("id") UUID afterId, @Param("n") int limit);

    /** Retention: rows older than the cutoff, any content type. */
    @Query("SELECT * FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at < :before LIMIT :n")
    List<ActivityViewByUserEntity> olderThan(@Param("u") UUID userId, @Param("before") Instant before,
                                             @Param("n") int limit);

    @Query("DELETE FROM activity_views_by_user WHERE user_id = :u AND last_viewed_at = :at " +
           "AND content_type = :t AND content_id = :id")
    void deleteRow(@Param("u") UUID userId, @Param("at") Instant lastViewedAt,
                   @Param("t") String contentType, @Param("id") UUID contentId);

    /** Account deletion: one partition tombstone. */
    @Query("DELETE FROM activity_views_by_user WHERE user_id = :u")
    void deletePartition(@Param("u") UUID userId);
}
