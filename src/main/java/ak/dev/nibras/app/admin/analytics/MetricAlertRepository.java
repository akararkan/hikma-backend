package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.util.UUID;

public interface MetricAlertRepository extends JdbcRepo<MetricAlert, UUID> {

    /** All fired alerts, newest first. */
    default Page<MetricAlert> browse(Pageable pageable) {
        return Paging.of(pageable, browseRows(Paging.limit(pageable), Paging.offset(pageable)), this::count);
    }

    @Query("""
        SELECT * FROM metric_alerts
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<MetricAlert> browseRows(@Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM metric_alerts WHERE day = :day AND metric = :metric")
    long countForDayAndMetric(@Param("day") String day, @Param("metric") String metric);
}
