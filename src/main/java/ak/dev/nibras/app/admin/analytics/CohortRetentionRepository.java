package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CohortRetentionRepository extends JdbcRepo<CohortRetention, UUID> {

    default List<CohortRetention> grid(List<String> weeks) {
        return gridArr(Sql.strings(weeks));
    }

    @Query("""
        SELECT * FROM cohort_retention_weekly
        WHERE cohort_week = ANY(:weeks)
        ORDER BY cohort_week DESC, week_offset ASC
        """)
    List<CohortRetention> gridArr(@Param("weeks") String[] weeks);

    @Query("SELECT * FROM cohort_retention_weekly WHERE cohort_week = :week AND week_offset = :offset")
    Optional<CohortRetention> cell(@Param("week") String week, @Param("offset") int offset);
}
