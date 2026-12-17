package ak.dev.nibras.app.moderation.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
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
 * One admin-tunable moderation knob. This is the table MODERATION_ROADMAP.md
 * §8.1 insists on: thresholds and hold durations live in the database, not in
 * {@code application.yaml}, so sensitivity can be retuned from the dashboard
 * without redeploying either service.
 *
 * <p>Key/value rather than the singleton-typed-row shape used by
 * {@code feed_ranking_config}, because the keyspace is genuinely open-ended:
 * six labels × two bands × thirteen entity types is already 150+ possible
 * overrides, and a column per knob would be unmaintainable. The trade-off is
 * that validation lives in {@code ModerationSettingsService} instead of in the
 * schema, so every write goes through it.</p>
 *
 * <p>A row exists only when an admin has overridden the bootstrap default from
 * {@code ModerationProperties}. Absent key = inherit.</p>
 */
@Table("moderation_settings")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationSetting {

    /**
     * Dotted key, e.g. {@code threshold.threat.high},
     * {@code threshold.post.insult.low}, {@code hold.post.ms},
     * {@code fallback.story}, {@code enabled.chat_message}.
     */
    @Id
    @Column("setting_key")
    private String settingKey;

    @Column("setting_value")
    private String settingValue;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    @Column("updated_by")
    private UUID updatedBy;

    @BeforeInsert
    @BeforeUpdate
    void stamp() {
        updatedAt = LocalDateTime.now();
    }
}
