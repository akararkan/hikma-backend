package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A message pinned in a conversation (Telegram-style). The message body itself
 * lives in Cassandra; this small Postgres row records <i>which</i> message ids
 * are pinned so "show pinned messages" is a cheap relational lookup. Multiple
 * messages may be pinned per conversation (newest pin first).
 */
@Table("conversation_pins")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConversationPin extends BaseAuditEntity {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("conversation_id")
    private UUID conversationId;

    @Column("message_id")
    private long messageId;

    @Column("pinned_by")
    private UUID pinnedBy;

    @Column("pinned_at")
    @Builder.Default
    private LocalDateTime pinnedAt = LocalDateTime.now();

    /** Null = until unpinned. Otherwise the pin disappears at this time (24 h / 7 d / 30 d presets). */
    @Column("expires_at")
    private LocalDateTime expiresAt;

    public boolean isLive() { return expiresAt == null || expiresAt.isAfter(LocalDateTime.now()); }
}
