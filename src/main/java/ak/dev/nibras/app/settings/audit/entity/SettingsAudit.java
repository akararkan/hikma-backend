package ak.dev.nibras.app.settings.audit.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Append-only audit trail for privacy- and security-relevant settings mutations
 * (spec §22.3). When a user reports "my account was public and I never changed
 * it", this table is the only way to answer.
 *
 * <p>Deliberately a dedicated table rather than the generic {@code AuditLog}
 * because it captures the specific {@code (key, oldValue, newValue)} shape the
 * spec mandates and is queried per-user for the "who changed what" view.</p>
 */
@Table("settings_audit")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SettingsAudit {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Dotted setting path, e.g. {@code privacy.bio} or {@code security.2fa}. */
    @Column("setting_key")
    private String settingKey;

    @Column("old_value")
    private String oldValue;

    @Column("new_value")
    private String newValue;

    @Column("ip")
    private String ip;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
