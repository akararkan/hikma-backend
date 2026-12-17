package ak.dev.nibras.app.settings.consent.entity;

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
 * Append-only consent evidence (spec §14). Each grant or revocation of a
 * data-sharing device permission (contacts, location, photos, …) is recorded
 * here with a timestamp and the app version that produced it.
 *
 * <p>This is what lets the platform demonstrate that contact synchronization
 * (§3) was consented to, and exactly when it was withdrawn. Rows are never
 * updated — a state change is a new row.</p>
 */
@Table("consent_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConsentEvent {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Permission scope, e.g. {@code CONTACTS}, {@code LOCATION}, {@code PHOTOS}. */
    @Column("scope")
    private String scope;

    /** True for a grant, false for a revocation. */
    @Column("granted")
    private boolean granted;

    /** Client app version at the time of the grant/revocation (optional). */
    @Column("app_version")
    private String appVersion;

    @Column("occurred_at")
    @InsertOnlyProperty
    private LocalDateTime occurredAt;

    @BeforeInsert
    void onCreate() {
        if (occurredAt == null) occurredAt = LocalDateTime.now();
    }
}
