package ak.dev.nibras.app.security.login.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Append-only login history (spec §12). One row per login attempt: timestamp,
 * IP, coarse geo, user agent, method and outcome. A new-device or new-country
 * login triggers the security alert path (which bypasses DND and channel prefs).
 */
@Table("login_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class LoginEvent {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("ts")
    private LocalDateTime ts;

    @Column("ip")
    private String ip;

    /** Coarse geo (country/region), never precise — best-effort. */
    @Column("coarse_geo")
    private String coarseGeo;

    @Column("user_agent")
    private String userAgent;

    /** PASSWORD | OTP | REFRESH | TWO_FA. */
    @Column("method")
    private String method;

    /** SUCCESS | FAILED | LOCKED. */
    @Column("outcome")
    private String outcome;

    @BeforeInsert
    void onCreate() {
        if (ts == null) ts = LocalDateTime.now();
    }
}
