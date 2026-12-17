package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

@Table("refresh_tokens")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class RefreshToken extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** Not a column — loaded with the row by {@code RefreshTokenHydrator}. */
    @Transient
    private User user;

    public UUID getUserId() {
        return user != null ? user.getId() : userId;
    }

    @Column("token")
    private String token;

    @Column("device_info")
    private String deviceInfo;

    @Column("ip_address")
    private String ipAddress;

    @Column("is_revoked")
    @Builder.Default
    private boolean isRevoked = false;

    @Column("expires_at")
    private LocalDateTime expiresAt;

    // ── Session metadata (spec §2.4 / §12) ──────────────────────────────────
    // Additive: this row is the source of truth for the Active Sessions screen.
    // All columns are nullable so existing tokens keep validating unchanged;
    // new sessions populate them. The raw-token storage above is intentionally
    // preserved to keep the existing refresh flow working.

    /** Stable session id — carried as the {@code sid} claim on the access token
     *  so a single session can be pinpointed for revoke / step-up / denylist. */
    @Column("sid")
    private UUID sid;

    /** Human-readable device label, e.g. "iPhone 15" or "Chrome on macOS". */
    @Column("device_name")
    private String deviceName;

    /** IOS | ANDROID | WEB | DESKTOP. */
    @Column("platform")
    private String platform;

    @Column("user_agent")
    private String userAgent;

    @Column("last_seen_at")
    private LocalDateTime lastSeenAt;

    /** Set when the session is revoked (mirrors {@link #isRevoked} with a timestamp). */
    @Column("revoked_at")
    private LocalDateTime revokedAt;

    /** A trusted device may skip the 2FA prompt until this instant. */
    @Column("trusted_until")
    private LocalDateTime trustedUntil;

    /** Stable hash of (platform, app-install-id, model) — NOT the IP. */
    @Column("device_fingerprint")
    private String deviceFingerprint;

    public boolean isExpired() {
        return LocalDateTime.now().isAfter(expiresAt);
    }

    public boolean isValid() {
        return !isRevoked && !isExpired();
    }

    public boolean isTrustedNow() {
        return trustedUntil != null && LocalDateTime.now().isBefore(trustedUntil);
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
    }
}
