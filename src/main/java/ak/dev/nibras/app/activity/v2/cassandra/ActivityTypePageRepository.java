package ak.dev.nibras.app.activity.v2.cassandra;

import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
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
 * Keyset pages over the existing {@code activity_by_user_and_type} table (partition {@code (user_id, activity_type)},
 * clustering {@code (created_at DESC, activity_id ASC)}). Writes stay in {@code UserActivityServiceImpl.write}.
 */
@Repository
public interface ActivityTypePageRepository extends CassandraRepository<UserActivityByTypeEntity, MapId> {

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at >= :from AND created_at < :to LIMIT :n")
    List<UserActivityByTypeEntity> pageDesc(@Param("u") UUID userId, @Param("t") String type,
                                            @Param("from") Instant from, @Param("to") Instant to, @Param("n") int limit);

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at >= :from AND created_at < :to ORDER BY created_at ASC LIMIT :n")
    List<UserActivityByTypeEntity> pageAsc(@Param("u") UUID userId, @Param("t") String type,
                                           @Param("from") Instant from, @Param("to") Instant to, @Param("n") int limit);

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at = :at AND activity_id > :id LIMIT :n")
    List<UserActivityByTypeEntity> tiesDesc(@Param("u") UUID userId, @Param("t") String type,
                                            @Param("at") Instant at, @Param("id") UUID afterId, @Param("n") int limit);

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at = :at AND activity_id < :id ORDER BY created_at ASC, activity_id DESC LIMIT :n")
    List<UserActivityByTypeEntity> tiesAsc(@Param("u") UUID userId, @Param("t") String type,
                                           @Param("at") Instant at, @Param("id") UUID afterId, @Param("n") int limit);

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t LIMIT :n")
    List<UserActivityByTypeEntity> newest(@Param("u") UUID userId, @Param("t") String type, @Param("n") int limit);

    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at = :at AND activity_id = :id")
    Optional<UserActivityByTypeEntity> findRow(@Param("u") UUID userId, @Param("t") String type,
                                               @Param("at") Instant at, @Param("id") UUID activityId);

    /** Retention: rows older than the cutoff. */
    @Query("SELECT * FROM activity_by_user_and_type WHERE user_id = :u AND activity_type = :t " +
           "AND created_at < :before LIMIT :n")
    List<UserActivityByTypeEntity> olderThan(@Param("u") UUID userId, @Param("t") String type,
                                             @Param("before") Instant before, @Param("n") int limit);
}
