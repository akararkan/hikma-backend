package ak.dev.nibras.app.admin.ops;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface JobRunRepository extends JdbcRepo<JobRun, UUID> {

    /** Most recent run of one job (rides idx_job_run_name). */
    @Query("SELECT * FROM job_runs WHERE job_name = :jobName ORDER BY started_at DESC LIMIT 1")
    Optional<JobRun> latestRun(@Param("jobName") String jobName);

    /**
     * Most recent run of EVERY job in one index-backed scan — the jobs
     * dashboard wants the latest row per registry entry, not a point query
     * per job.
     */
    @Query("""
        SELECT DISTINCT ON (job_name) *
        FROM job_runs
        ORDER BY job_name, started_at DESC
        """)
    List<JobRun> latestRunPerJob();

    default Page<JobRun> runsFor(String jobName, Pageable pageable) {
        return Paging.of(pageable, runsForRows(jobName, Paging.limit(pageable), Paging.offset(pageable)), () -> runsForCount(jobName));
    }

    @Query("""
        SELECT * FROM job_runs
        WHERE job_name = :jobName
        ORDER BY started_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<JobRun> runsForRows(@Param("jobName") String jobName,
                            @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM job_runs WHERE job_name = :jobName")
    long runsForCount(@Param("jobName") String jobName);

    @Modifying
    @Query("DELETE FROM job_runs WHERE started_at < :cutoff")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}
