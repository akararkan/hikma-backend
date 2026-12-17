package ak.dev.nibras.app.chat.entity;

import org.springframework.data.relational.core.mapping.Column;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

/**
 * Composite primary key for {@link ConversationMember} — one row per
 * (conversation, user).
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class ConversationMemberId implements Serializable {

    @Column("conversation_id")
    private UUID conversationId;

    @Column("user_id")
    private UUID userId;
}
