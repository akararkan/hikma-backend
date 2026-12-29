package ak.dev.nibras.app.chat.cassandra.entity;

import lombok.*;
import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The core message log — <b>one partition per {@code (conversation_id, bucket)}</b>,
 * clustered by the Snowflake {@code message_id} DESC so the newest message is
 * first and a page is a single-partition slice.
 *
 * <p>Reading the latest page or an older page both touch exactly one partition:
 * <pre>
 *   SELECT * FROM messages_by_conversation
 *   WHERE conversation_id = ? AND bucket = ? [AND message_id &lt; ?]
 *   LIMIT ?;
 * </pre>
 * The bucket comes straight from the Snowflake timestamp
 * ({@link ak.dev.nibras.app.chat.util.ChatBuckets#bucketOf(long)}), so writer and
 * reader agree with no stored coupling and the reader walks a known, bounded
 * bucket range.</p>
 */
@Table("messages_by_conversation")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class MessageByConversationEntity {

    @PrimaryKeyColumn(name = "conversation_id", type = PrimaryKeyType.PARTITIONED, ordinal = 0)
    private UUID conversationId;

    @PrimaryKeyColumn(name = "bucket", type = PrimaryKeyType.PARTITIONED, ordinal = 1)
    private Integer bucket;

    @PrimaryKeyColumn(name = "message_id", type = PrimaryKeyType.CLUSTERED, ordinal = 2,
                      ordering = Ordering.DESCENDING)
    private Long messageId;

    @Column("sender_id")       private UUID senderId;
    /** TEXT | IMAGE | VIDEO | VOICE | FILE | SYSTEM */
    @Column("type")            private String type;
    /** Null for pure-media messages. */
    @Column("body")            private String body;
    @Column("media")           private List<MediaRef> media;
    /** Snowflake id of the replied-to message, nullable. */
    @Column("reply_to_id")     private Long replyToId;
    /** Source conversation for a forwarded message, nullable. */
    @Column("forwarded_from")  private UUID forwardedFrom;
    @Column("mentions")        private Set<UUID> mentions;
    /** JSON poll payload for {@code POLL} messages (question/options/flags). */
    @Column("poll")            private String poll;
    /** JSON location payload for {@code LOCATION} messages. */
    @Column("location")        private String location;
    /** JSON contact payload for {@code CONTACT} messages. */
    /** JSON reference of a SHARE message: {"t":"POST","id":"…"} — never a copy of the content. */
    @Column("share")           private String share;
    @Column("contact")         private String contact;
    @Column("edited_at")       private Instant editedAt;
    /** Tombstone flag — the row stays so ordering/pagination don't break. */
    @Column("deleted")         private Boolean deleted;
    /** For SYSTEM messages: MEMBER_ADDED, TITLE_CHANGED, … */
    @Column("system_event")    private String systemEvent;
    /** JSON {"k":"i18n.key","p":{...}} for SYSTEM messages — structured parameters so clients localize (docs/chat/CHAT_GROUPS.md). */
    @Column("system_params")   private String systemParams;
    @Column("created_at")      private Instant createdAt;
    /**
     * Automated-moderation state ({@code ModerationStatus} name). NULL means the
     * row predates moderation or has cleared it, and reads as approved — the same
     * legacy convention the post/comment tables use. Anything else keeps the body
     * visible to its sender only until a verdict lands.
     */
    @Column("moderation_status") private String moderationStatus;
    /** Text moderation v2: the text is "limited" (delivered, but kept out of previews, search and guests). NULL = not limited, also for every older row. */
    @Column("limited") private Boolean limited;

    /**
     * True once the message has actually been fanned out — broadcast, bells,
     * inbox preview, gallery rows.
     *
     * <p>Not derivable from {@code moderationStatus} or {@code editedAt}: a
     * message held at send and later edited looks identical to one that was
     * delivered and then edited into a hold, and the two need opposite
     * treatment when the verdict lands — first delivery versus an edit
     * broadcast. Without this flag the first case is never delivered at all:
     * readable on refresh, but no recipient is ever told it arrived.</p>
     *
     * <p>NULL means the row predates moderation, and those were all
     * delivered.</p>
     */
    @Column("delivered") private Boolean delivered;
}
