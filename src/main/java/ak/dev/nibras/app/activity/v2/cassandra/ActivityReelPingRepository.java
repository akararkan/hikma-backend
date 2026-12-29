package ak.dev.nibras.app.activity.v2.cassandra;

import ak.dev.nibras.app.activity.cassandra.entity.ReelViewEntity;
import org.springframework.data.cassandra.core.mapping.MapId;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.data.cassandra.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Retention reads over the legacy per-watch {@code reel_views_by_user} table (watch history, so auto-delete covers it). */
@Repository
public interface ActivityReelPingRepository extends CassandraRepository<ReelViewEntity, MapId> {

    @Query("SELECT * FROM reel_views_by_user WHERE user_id = :u AND created_at < :before LIMIT :n")
    List<ReelViewEntity> olderThan(@Param("u") UUID userId, @Param("before") Instant before, @Param("n") int limit);
}
