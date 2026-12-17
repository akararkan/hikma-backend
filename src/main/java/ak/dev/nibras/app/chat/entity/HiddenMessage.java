package ak.dev.nibras.app.chat.entity;

import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * "Delete for me" marker: this user no longer sees this message, everyone else
 * still does. Composite key {@code (user_id, message_id)}.
 */
@Table("hidden_messages")
@Getter
@Setter
@NoArgsConstructor
public class HiddenMessage {

    @Id
    private Key id;

    @Column("conversation_id")
    private UUID conversationId;

    @Column("hidden_at")
    private LocalDateTime hiddenAt = LocalDateTime.now();

    public static HiddenMessage of(UUID userId, long messageId, UUID conversationId) {
        HiddenMessage hidden = new HiddenMessage();
        hidden.setId(new Key(userId, messageId));
        hidden.setConversationId(conversationId);
        return hidden;
    }

    public UUID getUserId() {
        return id.getUserId();
    }

    public long getMessageId() {
        return id.getMessageId();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        @Column("user_id")
        private UUID userId;
        @Column("message_id")
        private long messageId;
    }
}
