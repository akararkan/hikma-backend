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

    /** IOS | ANDROID | WEB. */
    @Column("platform")
    private String platform;

    @Column("last_seen_at")
    private LocalDateTime lastSeenAt;

    @BeforeInsert
    void onCreate() {
        if (lastSeenAt == null) lastSeenAt = LocalDateTime.now();
    }
}
