package ak.dev.nibras.app.settings.notification.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A device push token (spec §8 token hygiene). Stored per session; deleted on
 * logout and on a provider {@code UNREGISTERED} response so invalid tokens don't
 * slowly poison delivery metrics.
 */
@Table("push_tokens")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PushToken {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Owning session id (matches {@code RefreshToken.sid}) so logout can purge. */
    @Column("sid")
    private UUID sid;

    /** FCM | APNS. */
    @Column("provider")
    private String provider;

    @Column("token")
    private String token;

    /** SHA-256 (hex) of {@link #token}: the unique key of a device. Kept in step by the hooks below. */
    @Column("token_hash")
    private String tokenHash;

    /** IOS | ANDROID | WEB. */
    @Column("platform")
    private String platform;

    @Column("last_seen_at")
    private LocalDateTime lastSeenAt;

    /** Device language (en|ar|ckb|kmr) — server-side push text is rendered in it. Refreshed on app start. */
    @Column("locale")
    private String locale;

    @Column("app_version")
    private String appVersion;

    /** Set instead of deleting when a platform reports the token unusable but we want the audit trail. */
    @Column("disabled_at")
    private LocalDateTime disabledAt;

    @Column("created_at")
    @org.springframework.data.relational.core.mapping.InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    @BeforeInsert
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (lastSeenAt == null) lastSeenAt = now;
        if (createdAt == null) createdAt = now;
        updatedAt = now;
        tokenHash = hashOf(token);
    }

    @ak.dev.nibras.app.common.jdbc.BeforeUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
        tokenHash = hashOf(token);
    }

    public static String hashOf(String token) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
