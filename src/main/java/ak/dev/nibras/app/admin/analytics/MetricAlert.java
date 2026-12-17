package ak.dev.nibras.app.admin.analytics;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/** One anomaly flag from the z-score scan (analytics-kpis.md §11 {@code metric_alerts}). */
@Table("metric_alerts")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MetricAlert {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("day")
    private String day;

    @Column("metric")
    private String metric;

    @Column("z")
    private double z;

    @Column("value")
    private long value;

    @Column("mean")
    private double mean;

    @Column("sd")
    private double sd;

    @Column("severity")
    private String severity;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
