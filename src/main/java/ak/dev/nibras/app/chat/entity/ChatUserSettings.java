package ak.dev.nibras.app.chat.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.UUID;

/**
 * Per-user chat privacy settings (WhatsApp/Telegram style). Read receipts and
 * last-seen are <b>symmetric</b>: if you turn read receipts off, you also stop
 * seeing others' read receipts. Row is created lazily with all-on defaults.
 */
@Table("chat_user_settings")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatUserSettings extends AuditedAggregate {

    /** The user id is the primary key (one settings row per user). */
    @Id
    @Column("user_id")
    private UUID userId;

    /** Send + see blue-tick read receipts. Off ⇒ your reads aren't reported and you
     *  don't see others' (symmetric). */
    @Column("read_receipts_enabled")
    @Builder.Default
    private boolean readReceiptsEnabled = true;

    /** Expose your "last seen" / online status to others. Off ⇒ others can't see it
     *  and (symmetric) you can't see theirs. */
    @Column("last_seen_visible")
    @Builder.Default
    private boolean lastSeenVisible = true;

    /** Emit typing indicators. Off ⇒ your typing isn't shown (and you won't be shown others'). */
    @Column("typing_indicators_enabled")
    @Builder.Default
    private boolean typingIndicatorsEnabled = true;

    public static ChatUserSettings defaults(UUID userId) {
        return ChatUserSettings.builder().userId(userId).build();
    }
}
