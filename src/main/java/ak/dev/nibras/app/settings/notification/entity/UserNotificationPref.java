package ak.dev.nibras.app.settings.notification.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.notification.enums.NotificationChannel;
import lombok.*;

import java.util.UUID;

/**
 * One cell of the notification preference matrix (spec §8):
 * {@code (user, eventType, channel) → enabled}. An <em>absent</em> row means
 * "platform default" (resolved in {@code NotificationDefaults}), never "off".
 *
 * <p>{@code eventType} is a free-form string key (typically a
 * {@code NotificationType} name, but also synthetic keys like
 * {@code SECURITY_ALERT}) so the matrix evolves without touching the exhaustive
 * notification-type enum or its email-template switch.</p>
 */
@Table("user_notification_prefs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserNotificationPref {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("event_type")
    private String eventType;

    @Column("channel")
    private NotificationChannel channel;

    @Column("enabled")
    private boolean enabled;
}
