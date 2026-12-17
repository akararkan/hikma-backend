package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A message a user has starred / bookmarked (WhatsApp "Starred", Telegram
 * "Saved"). Per-user; the same message can be starred by many users. Relational
 * so "my starred messages" is a cheap indexed Postgres query.
 */
@Table("message_stars")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MessageStar extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("conversation_id")
    private UUID conversationId;

    @Column("message_id")
    private long messageId;

    @Column("starred_at")
    @Builder.Default
    private LocalDateTime starredAt = LocalDateTime.now();
}
