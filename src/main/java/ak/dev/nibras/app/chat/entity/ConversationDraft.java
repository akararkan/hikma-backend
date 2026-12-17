package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.List;
import java.util.UUID;

/**
 * A per-user unsent draft for one conversation (Telegram drafts). One row per
 * (user, conversation); saving overwrites, sending/clearing deletes.
 */
@Table("conversation_drafts")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConversationDraft extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("conversation_id")
    private UUID conversationId;

    @Column("body")
    private String body;

    /** Pre-uploaded attachments waiting in the draft. */
    @Column("media")
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private MediaRefList media;

    /** Snowflake id of the message being replied to, carried by the draft. */
    @Column("reply_to_id")
    private Long replyToId;

    public List<MediaRefDto> getMedia() {
        return media == null ? null : media.items();
    }

    public void setMedia(List<MediaRefDto> media) {
        this.media = MediaRefList.of(media);
    }

    /** Lets {@code builder().media(list)} keep taking the plain list. */
    public static class ConversationDraftBuilder {
        public ConversationDraftBuilder media(List<MediaRefDto> media) {
            this.media = MediaRefList.of(media);
            return this;
        }
    }
}
