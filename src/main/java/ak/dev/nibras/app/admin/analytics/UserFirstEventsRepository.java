package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.UUID;

public interface UserFirstEventsRepository extends JdbcRepo<UserFirstEvents, UUID> {

    default long countFirstSeen(Collection<UUID> cohort) {
        return countFirstSeenArr(Sql.uuids(cohort));
    }

    @Query("SELECT COUNT(*) FROM user_first_events WHERE user_id = ANY(:cohort) AND first_seen IS NOT NULL")
    long countFirstSeenArr(@Param("cohort") UUID[] cohort);

    default long countProfileCompleted(Collection<UUID> cohort) {
        return countProfileCompletedArr(Sql.uuids(cohort));
    }

    @Query("SELECT COUNT(*) FROM user_first_events WHERE user_id = ANY(:cohort) AND profile_completed_at IS NOT NULL")
    long countProfileCompletedArr(@Param("cohort") UUID[] cohort);

    default long countFirstFollow(Collection<UUID> cohort) {
        return countFirstFollowArr(Sql.uuids(cohort));
    }

    @Query("SELECT COUNT(*) FROM user_first_events WHERE user_id = ANY(:cohort) AND first_follow_at IS NOT NULL")
    long countFirstFollowArr(@Param("cohort") UUID[] cohort);

    default long countFirstContent(Collection<UUID> cohort) {
        return countFirstContentArr(Sql.uuids(cohort));
    }

    @Query("SELECT COUNT(*) FROM user_first_events WHERE user_id = ANY(:cohort) AND first_content_at IS NOT NULL")
    long countFirstContentArr(@Param("cohort") UUID[] cohort);
}
