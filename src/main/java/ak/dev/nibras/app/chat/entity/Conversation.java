package ak.dev.nibras.app.chat.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.chat.dto.GroupSettings;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.common.BaseAuditEntity;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Relational metadata for a conversation (DIRECT or GROUP). The message log
 * itself lives in Cassandra; this Postgres row answers "list my conversations",
 * "who owns this group", "what were the last-message preview + timestamp for the
 * inbox", and holds the denormalised pointers that make the inbox a pure Postgres
 * join with no Cassandra touch.
 */
@Table("conversations")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Conversation extends BaseAuditEntity {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("type")
    private ConversationType type;

    /** Null for DIRECT. */
    @Column("title")
    private String title;

    /** Group description / topic (GROUP only). */
    @Column("description")
    private String description;

    /** R2/S3 key for the group avatar (GROUP only). */
    @Column("avatar_key")
    private String avatarKey;

    /**
     * Disappearing-messages timer in seconds (0 = off). When &gt; 0, every new
     * message is written to Cassandra with this TTL so it auto-deletes after the
     * window — WhatsApp "disappearing messages" / Telegram auto-delete.
     */
    @Column("disappearing_seconds")
    @Builder.Default
    private int disappearingSeconds = 0;

    /** The creator/owner. For DIRECT, an arbitrary-but-stable participant. */
    @Column("owner_id")
    private UUID ownerId;

    /**
     * Deterministic key {@code min(a,b):max(a,b)} for DIRECT conversations so the
     * {@code UNIQUE} constraint makes "get or create DM" race-safe. Null for GROUP
     * (Postgres permits many NULLs under a unique constraint).
     */
    @Column("direct_key")
    private String directKey;

    /** Snowflake id of the newest message — drives inbox ordering + gap sync. */
    @Column("last_message_id")
    private Long lastMessageId;

    @Column("last_message_at")
    private LocalDateTime lastMessageAt;

    @Column("last_message_preview")
    private String lastMessagePreview;

    /** Who sent the newest message (null: unknown, a system note, or held by moderation). Migration 035. */
    @Column("last_message_sender_id")
    private UUID lastMessageSenderId;

    /** The newest message was deleted for everyone; the preview then reads "Message deleted". Migration 035. */
    @Column("last_message_deleted")
    @Builder.Default
    private boolean lastMessageDeleted = false;

    /** Live member count — the fan-out strategy cutoff (eager unread ≤ 256). */
    @Column("member_count")
    @Builder.Default
    private int memberCount = 0;

    /** GROUP settings as JSONB — add knobs without a migration. Null for DIRECT. */
    @Column("group_settings")
    private GroupSettings groupSettings;

    /** Owner soft-delete of a group (hides it for everyone; message log retained). */
    @Column("deleted_at")
    private LocalDateTime deletedAt;

    /**
     * Automated-moderation state of the title/description
     * ({@code ModerationStatus} name; docs/moderation/). NULL means "predates
     * moderation or has cleared" and reads as approved.
     *
     * <p>Deliberately a NEW column rather than a widening of {@code type} or any
     * existing enum: adding one avoids the stale {@code *_check} constraint an
     * older database may still carry on the existing columns.</p>
     */
    @Column("moderation_status")
    private String moderationStatus;

    public boolean isGroup() {
        return type == ConversationType.GROUP;
    }

    public boolean isDirect() {
        return type == ConversationType.DIRECT;
    }

    /** BF1: the owner's private "Saved messages" conversation. */
    public boolean isSaved() {
        return type == ConversationType.SAVED;
    }
}
