package ak.dev.nibras.app.activity.v2.cassandra;

import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ActivityViewStateRepository extends CassandraRepository<ActivityViewStateEntity, MapId> {

    @Query("SELECT * FROM activity_view_state WHERE user_id = :u AND content_type = :t AND content_id = :id")
    Optional<ActivityViewStateEntity> find(@Param("u") UUID userId, @Param("t") String contentType,
                                           @Param("id") UUID contentId);

    /** One page's states in one query (IN on the last clustering column). Keep the set bounded (a page). */
    List<ActivityViewStateEntity> findAllByUserIdAndContentTypeAndContentIdIn(UUID userId, String contentType,
                                                                              Collection<UUID> contentIds);

    /** The hub count source: rows of one type, capped. */
    @Query("SELECT * FROM activity_view_state WHERE user_id = :u AND content_type = :t LIMIT :n")
    List<ActivityViewStateEntity> listType(@Param("u") UUID userId, @Param("t") String contentType,
                                           @Param("n") int limit);

    @Query("DELETE FROM activity_view_state WHERE user_id = :u AND content_type = :t AND content_id = :id")
    void deleteRow(@Param("u") UUID userId, @Param("t") String contentType, @Param("id") UUID contentId);

    @Query("DELETE FROM activity_view_state WHERE user_id = :u")
    void deletePartition(@Param("u") UUID userId);
}
