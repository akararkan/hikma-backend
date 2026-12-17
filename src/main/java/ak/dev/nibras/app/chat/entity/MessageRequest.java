package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.chat.enums.MessageRequestStatus;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.UUID;

/**
 * Messenger-style "Message Request" — the inbox for first contact from someone
 * you are not connected to. Exactly one pending row per (recipient, requester)
 * is enforced by the unique constraint, which is the anti-spam backbone.
 */
@Table("message_requests")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MessageRequest extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("conversation_id")
    private UUID conversationId;

    /** Who sent the first message. */
    @Column("requester_id")
    private UUID requesterId;

    /** Who must accept. */
    @Column("recipient_id")
    private UUID recipientId;

    @Column("status")
    @Builder.Default
    private MessageRequestStatus status = MessageRequestStatus.PENDING;

    @Column("first_message_id")
    private long firstMessageId;

    /**
     * Count of messages the stranger has sent into this un-accepted thread — used
     * to cap pre-acceptance spam (further sends blocked once the cap is hit).
     */
    @Column("message_count")
    @Builder.Default
    private int messageCount = 1;
}
