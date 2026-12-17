package ak.dev.nibras.app.admin.analytics;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Per-metric anomaly thresholds (analytics-kpis.md §9/§11 — editable defaults). */
@Table("analytics_alert_config")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AnalyticsAlertConfig {

    @Id
    @Column("metric")
    private String metric;

    @Column("z_warn")
    @Builder.Default
    private double zWarn = 2.5;

    @Column("z_alert")
    @Builder.Default
    private double zAlert = 3.5;

    /** Metrics below this daily mean are skipped (small numbers → useless z). */
    @Column("min_volume")
    @Builder.Default
    private long minVolume = 50;

    @Column("enabled")
    @Builder.Default
    private boolean enabled = true;
}
