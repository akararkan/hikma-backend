package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One retention-grid cell (analytics-kpis.md §4.4/§6.4
 * {@code cohort_retention_weekly}): of the users who signed up in
 * {@code cohortWeek}, how many were active in week {@code weekOffset}.
 * Recomputed idempotently by {@code WeeklyCohortJob} (unique cell upsert).
 */
@Table("cohort_retention_weekly")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CohortRetention {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    /** ISO Monday of the signup week, e.g. 2026-07-27. */
    @Column("cohort_week")
    private String cohortWeek;

    @Column("week_offset")
    private int weekOffset;

    @Column("cohort_size")
    private long cohortSize;

    @Column("active_count")
    private long activeCount;

    @Column("computed_at")
    private LocalDateTime computedAt;
}
