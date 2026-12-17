package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import ak.dev.nibras.app.chat.enums.ScheduledMessageStatus;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * A message queued to send at a future time (Telegram "Schedule message"). A
 * scheduler polls for due rows and runs them through the normal send path, so
 * scheduled sends get the same permission checks, idempotency, fan-out and
 * realtime as a live send.
 */
@Table("scheduled_messages")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ScheduledMessage extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("conversation_id")
    private UUID conversationId;

    @Column("sender_id")
    private UUID senderId;

    @Column("scheduled_at")
    private LocalDateTime scheduledAt;

    @Column("type")
    private String type;

    @Column("body")
    private String body;

    @Column("media")
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private MediaRefList media;

    @Column("reply_to_id")
    private Long replyToId;

    /** Send silently (no push notification) when the schedule fires. */
    @Column("silent")
    @Builder.Default
    private boolean silent = false;

    /** Idempotency key reused when the scheduler actually sends. */
    @Column("client_nonce")
    private String clientNonce;

    @Column("status")
    @Builder.Default
    private ScheduledMessageStatus status = ScheduledMessageStatus.PENDING;

    /** The Snowflake id of the message actually sent (set when status → SENT). */
    @Column("sent_message_id")
    private Long sentMessageId;

    public List<MediaRefDto> getMedia() {
        return media == null ? null : media.items();
    }

    public void setMedia(List<MediaRefDto> media) {
        this.media = MediaRefList.of(media);
    }

    /** Lets {@code builder().media(list)} keep taking the plain list. */
    public static class ScheduledMessageBuilder {
        public ScheduledMessageBuilder media(List<MediaRefDto> media) {
            this.media = MediaRefList.of(media);
            return this;
        }
    }
}
