package ak.dev.nibras.app.chat.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.common.BaseAuditEntity;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Membership + per-user read/inbox state for a conversation. Kept in one row
 * (rather than split across a separate read-state table) so the inbox join and
 * the "advance read marker / bump unread" writes stay single-table.
 *
 * <p>Both halves of the key are plain ids: the inbox batch-loads the
 * conversations of a page, and the {@code User} is never needed for a member
 * row — only its id.</p>
 */
@Table("conversation_members")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ConversationMember extends BaseAuditEntity {

    @Id
    private ConversationMemberId id;


    @Column("role")
    @Builder.Default
    private MemberRole role = MemberRole.MEMBER;

    @Column("status")
    @Builder.Default
    private MemberStatus status = MemberStatus.ACTIVE;

    /** High-water read marker — Snowflake id of the last message this user read. */
    @Column("last_read_message_id")
    @Builder.Default
    private long lastReadMessageId = 0L;

    /** High-water DELIVERED marker — Snowflake id of the last message that reached
     *  this user's device (advanced by {@code /delivered}). Drives the DM double-tick. */
    @Column("last_delivered_message_id")
    @Builder.Default
    private long lastDeliveredMessageId = 0L;

    @Column("unread_count")
    @Builder.Default
    private int unreadCount = 0;

    /** User explicitly "marked as unread" (WhatsApp/Telegram) — keeps the chat
     *  flagged unread in the inbox even when the read marker is current, until it
     *  is next opened/read. */
    @Column("marked_unread")
    @Builder.Default
    private boolean markedUnread = false;

    /** Null = not muted. Mute suppresses push but NOT the unread count. */
    @Column("muted_until")
    private LocalDateTime mutedUntil;

    @Column("pinned")
    @Builder.Default
    private boolean pinned = false;

    @Column("archived")
    @Builder.Default
    private boolean archived = false;

    /**
     * Per-user clear point ("clear chat" / "delete for me") as a Snowflake
     * high-water mark. When &gt; 0, everything up to and including this message id
     * is hidden on this member's side — every read path floors at it. 0 = never
     * cleared. Whether the ROW also disappears from the inbox is a separate axis:
     * see {@link #deletedAt}.
     */
    @Column("cleared_before_message_id")
    @Builder.Default
    private long clearedBeforeMessageId = 0L;

    /**
     * "Delete conversation for me" visibility flag. Non-null = the caller deleted
     * their copy: the row drops out of both the inbox and the archived list and
     * re-surfaces (showing only newer messages) once a message with an id above
     * {@link #clearedBeforeMessageId} arrives. Null = listed normally — which is
     * how "clear chat" differs from delete: clear advances the floor but leaves
     * this null, so the emptied row keeps its place in the inbox. Existing rows
     * that were deleted-for-me under the old single-column scheme must be
     * back-filled ({@code UPDATE conversation_members SET deleted_at = updated_at
     * WHERE cleared_before_message_id > 0}) or they pop back into inboxes as
     * empty rows.
     */
    @Column("deleted_at")
    private LocalDateTime deletedAt;

    @Column("joined_at")
    @InsertOnlyProperty
    @Builder.Default
    private LocalDateTime joinedAt = LocalDateTime.now();

    /** How this member arrived: OWNER | INVITE_LINK | ADDED_BY_ADMIN.
     *  Null on legacy rows. */
    @Column("join_source")
    private String joinSource;

    /**
     * First message id this member may read (group history rule — docs/chat/CHAT_GROUPS.md). 0 = no floor from this
     * source. Stamped once, when they join, from the group's history mode (OFF / LAST_50 / ALL).
     */
    @Column("history_from_message_id")
    @Builder.Default
    private long historyFromMessageId = 0L;

    /** Mute everything except @mentions of me (and replies to me). */
    @Column("mentions_only")
    @Builder.Default
    private boolean mentionsOnly = false;

    /**
     * BF1: unread @mentions of this member (bumped by one SQL statement per message in {@code GroupStore.bumpMentions},
     * cleared when they read past the oldest one). READ-ONLY here so an entity save can never overwrite a concurrent bump.
     */
    @Column("mention_count")
    @org.springframework.data.annotation.ReadOnlyProperty
    @Builder.Default
    private int mentionCount = 0;

    /** BF1: the OLDEST unread message that mentions this member — the "jump to my mention" target. Read-only, see above. */
    @Column("first_mention_message_id")
    @org.springframework.data.annotation.ReadOnlyProperty
    private Long firstMentionMessageId;

    public boolean isActive()      { return status == MemberStatus.ACTIVE; }
    public boolean canRead()       { return status == MemberStatus.ACTIVE || status == MemberStatus.RESTRICTED; }
    public boolean isOwner()       { return role == MemberRole.OWNER; }
    public boolean isAdminOrOwner(){ return role == MemberRole.OWNER || role == MemberRole.ADMIN; }

    /** Build a fresh ACTIVE membership row for {@code userId} in {@code c}. */
    public static ConversationMember of(Conversation c, UUID userId, MemberRole role) {
        return of(c, userId, role, null);
    }

    /** Variant stamping the join source (stats "source of joins"). */
    public static ConversationMember of(Conversation c, UUID userId, MemberRole role, String joinSource) {
        return of(c, userId, role, joinSource, 0L);
    }

    /** Variant that also stamps the history floor (group history rule). */
    public static ConversationMember of(Conversation c, UUID userId, MemberRole role, String joinSource,
                                        long historyFromMessageId) {
        return ConversationMember.builder()
                .historyFromMessageId(historyFromMessageId)
                .id(new ConversationMemberId(c.getId(), userId))
                .role(role)
                .status(MemberStatus.ACTIVE)
                .joinedAt(LocalDateTime.now())
                .joinSource(joinSource)
                .build();
    }
}
