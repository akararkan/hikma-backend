package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.util.Collection;
import java.time.LocalDateTime;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.ConversationMemberId;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConversationMemberRepository
        extends JdbcRepo<ConversationMember, ConversationMemberId> {

    @Query("SELECT * FROM conversation_members WHERE conversation_id = :cid AND user_id = :uid")
    Optional<ConversationMember> findMember(@Param("cid") UUID conversationId,
                                            @Param("uid") UUID userId);

    /**
     * The inbox: my member rows, pinned first then newest activity. The service
     * loads the page's conversations in one batch for the previews.
     *
     * <p>Conversations where I am the recipient of a still-PENDING message request
     * are excluded here — they live in the separate Requests inbox until I accept.
     * The requester keeps seeing the thread in their normal inbox.</p>
     */
    default Page<ConversationMember> findInbox(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findInboxRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countInbox(userId));
    }

    String INBOX_FROM = """
        FROM conversation_members m
        JOIN conversations c ON c.id = m.conversation_id
        WHERE m.user_id = :uid
          AND m.status = 'ACTIVE'
          AND m.archived = false
          AND c.deleted_at IS NULL
          AND (m.deleted_at IS NULL
               OR (c.last_message_id IS NOT NULL AND c.last_message_id > m.cleared_before_message_id))
          AND NOT EXISTS (
              SELECT 1 FROM message_requests r
              WHERE r.conversation_id = c.id
                AND r.recipient_id = :uid
                AND r.status = 'PENDING')
        """;

    @Query("SELECT m.* " + INBOX_FROM
            + " ORDER BY m.pinned DESC, c.last_message_at DESC NULLS LAST LIMIT :limit OFFSET :offset")
    List<ConversationMember> findInboxRows(@Param("uid") UUID userId,
                                           @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + INBOX_FROM)
    long countInbox(@Param("uid") UUID userId);

    default Page<ConversationMember> findArchived(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findArchivedRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countArchived(userId));
    }

    String ARCHIVED_FROM = """
        FROM conversation_members m
        JOIN conversations c ON c.id = m.conversation_id
        WHERE m.user_id = :uid AND m.archived = true
          AND m.status = 'ACTIVE'
          AND c.deleted_at IS NULL
          AND (m.deleted_at IS NULL
               OR (c.last_message_id IS NOT NULL AND c.last_message_id > m.cleared_before_message_id))
        """;

    @Query("SELECT m.* " + ARCHIVED_FROM + " ORDER BY c.last_message_at DESC NULLS LAST LIMIT :limit OFFSET :offset")
    List<ConversationMember> findArchivedRows(@Param("uid") UUID userId,
                                              @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) " + ARCHIVED_FROM)
    long countArchived(@Param("uid") UUID userId);

    /** All members of a conversation (member-list endpoint). */
    default Page<ConversationMember> findByConversation(UUID conversationId, Pageable pageable) {
        return Paging.of(pageable,
                findByConversationRows(conversationId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByConversation(conversationId));
    }

    @Query("SELECT * FROM conversation_members WHERE conversation_id = :cid LIMIT :limit OFFSET :offset")
    List<ConversationMember> findByConversationRows(@Param("cid") UUID conversationId,
                                                    @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM conversation_members WHERE conversation_id = :cid")
    long countByConversation(@Param("cid") UUID conversationId);

    /**
     * The "other" members of a set of conversations — used to resolve DIRECT peers
     * for the inbox in one round-trip (each DIRECT yields exactly one row).
     */
    default List<ConversationMember> findPeers(java.util.Collection<UUID> conversationIds, UUID me) {
        return findPeersArr(Sql.uuids(conversationIds), me);
    }

    @Query("SELECT * FROM conversation_members WHERE conversation_id = ANY(:cids) AND user_id <> :me")
    List<ConversationMember> findPeersArr(@Param("cids") UUID[] conversationIds, @Param("me") UUID me);

    @Query("SELECT * FROM conversation_members WHERE conversation_id = :cid")
    List<ConversationMember> findAllByConversation(@Param("cid") UUID conversationId);

    /** Membership rows of ONE conversation for a set of users — the batch
     *  existence check for group add (replaces a per-candidate point read). */
    default List<ConversationMember> findMembersIn(UUID conversationId, java.util.Collection<UUID> userIds) {
        return findMembersInArr(conversationId, Sql.uuids(userIds));
    }

    @Query("SELECT * FROM conversation_members WHERE conversation_id = :cid AND user_id = ANY(:uids)")
    List<ConversationMember> findMembersInArr(@Param("cid") UUID conversationId, @Param("uids") UUID[] userIds);

    /** My membership rows across a set of conversations (for per-conversation
     *  history-floor resolution in cross-conversation search). */
    default List<ConversationMember> findMyMembershipsIn(UUID userId, java.util.Collection<UUID> conversationIds) {
        return findMyMembershipsInArr(userId, Sql.uuids(conversationIds));
    }

    @Query("SELECT * FROM conversation_members WHERE user_id = :uid AND conversation_id = ANY(:cids)")
    List<ConversationMember> findMyMembershipsInArr(@Param("uid") UUID userId, @Param("cids") UUID[] conversationIds);

    /** Advance a single member's OWN read marker (used for the sender on send, so a
     *  user is never shown as unread on their own latest message). Only moves forward. */
    @Modifying
    @Query("""
        UPDATE conversation_members SET last_read_message_id = :mid, unread_count = 0, marked_unread = false
         WHERE conversation_id = :cid AND user_id = :uid AND last_read_message_id < :mid
        """)
    int advanceOwnMarker(@Param("cid") UUID conversationId, @Param("uid") UUID userId, @Param("mid") long messageId);

    /**
     * The READ marker as one atomic statement (docs/chat/BRIEF.md §15): only moves forward, never past the
     * conversation's last message (a client cannot claim to have read the future), implies delivered, and touches
     * only these columns, so a concurrent unread bump, mute or removal is never overwritten. Returns 1 when it moved.
     */
    @Modifying
    @Query("""
        UPDATE conversation_members m
           SET last_read_message_id      = LEAST(:mid, COALESCE(c.last_message_id, 0)),
               last_delivered_message_id = GREATEST(m.last_delivered_message_id, LEAST(:mid, COALESCE(c.last_message_id, 0))),
               unread_count              = CASE WHEN :mid >= COALESCE(c.last_message_id, 0) THEN 0 ELSE m.unread_count END
          FROM conversations c
         WHERE c.id = m.conversation_id AND m.conversation_id = :cid AND m.user_id = :uid
           AND m.last_read_message_id < LEAST(:mid, COALESCE(c.last_message_id, 0))
        """)
    int advanceReadMarker(@Param("cid") UUID conversationId, @Param("uid") UUID userId, @Param("mid") long messageId);

    /** Opening a chat clears "marked unread" — this column only. */
    @Modifying
    @Query("UPDATE conversation_members SET marked_unread = false WHERE conversation_id = :cid AND user_id = :uid AND marked_unread")
    int clearMarkedUnread(@Param("cid") UUID conversationId, @Param("uid") UUID userId);

    /** Advance a member's DELIVERED marker (device received the message). Only moves forward. */
    @Modifying
    @Query("""
        UPDATE conversation_members SET last_delivered_message_id = :mid
         WHERE conversation_id = :cid AND user_id = :uid AND last_delivered_message_id < :mid
        """)
    int advanceDeliveredMarker(@Param("cid") UUID conversationId, @Param("uid") UUID userId, @Param("mid") long messageId);

    /** Set the explicit "marked as unread" flag on my membership. */
    @Modifying
    @Query("UPDATE conversation_members SET marked_unread = :flag WHERE conversation_id = :cid AND user_id = :uid")
    int setMarkedUnread(@Param("cid") UUID conversationId, @Param("uid") UUID userId, @Param("flag") boolean flag);

    /** Members who have SEEN (read marker ≥) a message — the group "seen by" set. */
    @Query("""
        SELECT user_id FROM conversation_members
        WHERE conversation_id = :cid AND last_read_message_id >= :messageId
          AND user_id <> :exclude
        """)
    List<UUID> findSeenBy(@Param("cid") UUID conversationId,
                  @Param("messageId") long messageId,
                  @Param("exclude") UUID exclude);

    /** Conversation ids the user can read — the membership scope for cross-conversation search. */
    @Query("""
        SELECT conversation_id FROM conversation_members
        WHERE user_id = :uid
          AND status IN ('ACTIVE', 'RESTRICTED')
        """)
    List<UUID> findMyConversationIds(@Param("uid") UUID userId);

    /** Members who can still SEE the conversation — not deleted-for-me, or holding
     *  unseen post-floor messages. Zero means every side has walked away, which is
     *  the purge job's eligibility test (re-run inside its transaction). */
    @Query("""
        SELECT COUNT(*) FROM conversation_members m
        JOIN conversations c ON c.id = m.conversation_id
        WHERE m.conversation_id = :cid
          AND (m.deleted_at IS NULL
               OR (c.last_message_id IS NOT NULL AND c.last_message_id > m.cleared_before_message_id))
        """)
    long countMembersWhoCanSee(@Param("cid") UUID conversationId);

    /** The lowest clear floor among a conversation's members — the highest
     *  message id NOBODY may read is everything at or below this. 0 when a
     *  member never cleared (or there are no members). Purge eligibility only. */
    @Query("SELECT COALESCE(MIN(cleared_before_message_id), 0) FROM conversation_members WHERE conversation_id = :cid")
    long minClearedFloor(@Param("cid") UUID conversationId);

    /** Drop every membership row of a conversation — the purge job's final
     *  transaction only; nothing else may bulk-remove members. */
    @Modifying
    @Query("DELETE FROM conversation_members WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);

    /**
     * Account hard-purge: mark every membership of the purged user
     * deleted-for-me with the floor at the conversation's current head. Without
     * this, a DM whose peer's ACCOUNT was purged can never satisfy "every
     * member has walked away" and survives the conversation purge forever —
     * the dead user's member row (deletedAt NULL) counts as someone who can
     * still see it. Native: the per-row floor is a correlated lookup.
     */
    @Modifying
    @Query(value = """
        UPDATE conversation_members m
           SET deleted_at = :now,
               cleared_before_message_id = GREATEST(m.cleared_before_message_id,
                   COALESCE((SELECT c.last_message_id FROM conversations c WHERE c.id = m.conversation_id), 0))
         WHERE m.user_id = :uid AND m.deleted_at IS NULL
        """)
    int markAllDeletedForPurgedUser(@Param("uid") UUID userId, @Param("now") java.time.LocalDateTime now);

    /** Active member ids — the eager unread-fanout + realtime recipient set. */
    @Query("SELECT user_id FROM conversation_members WHERE conversation_id = :cid AND status = 'ACTIVE'")
    List<UUID> findActiveMemberIds(@Param("cid") UUID conversationId);

    /** Members who can read (ACTIVE or RESTRICTED) — realtime recipients for edits/deletes. */
    @Query("""
        SELECT user_id FROM conversation_members
        WHERE conversation_id = :cid
          AND status IN ('ACTIVE', 'RESTRICTED')
        """)
    List<UUID> findReadableMemberIds(@Param("cid") UUID conversationId);

    @Query("SELECT COUNT(*) FROM conversation_members WHERE conversation_id = :cid AND status = :status")
    long countByIdConversationIdAndStatus(@Param("cid") UUID conversationId, @Param("status") MemberStatus status);

    /**
     * Eager unread fan-out for small conversations: one bulk write bumps every
     * active member except the sender. Skipped above the large-group cutoff where
     * unread is computed lazily instead.
     */
    @Modifying
    @Query("""
        UPDATE conversation_members
           SET unread_count = unread_count + 1
         WHERE conversation_id = :cid
           AND user_id <> :sender
           AND status IN ('ACTIVE', 'RESTRICTED')
        """)
    int bumpUnreadForOthers(@Param("cid") UUID conversationId, @Param("sender") UUID senderId);

    /** "Read by" for a message in a group: members whose marker has reached it. */
    @Query("""
        SELECT user_id FROM conversation_members
        WHERE conversation_id = :cid AND last_read_message_id >= :messageId
          AND user_id <> :exclude
        """)
    List<UUID> findReadersOf(@Param("cid") UUID conversationId,
                  @Param("messageId") long messageId,
                  @Param("exclude") UUID exclude);

    /** Sum of unread across all my active conversations — the badge rebuild.
     *  A soft-deleted conversation must not count: deleting a group
     *  leaves every member row ACTIVE with its unreadCount intact, and without
     *  this filter those dead counts sat in everyone's badge forever. */
    @Query("""
        SELECT COALESCE(SUM(m.unread_count), 0) FROM conversation_members m
        JOIN conversations c ON c.id = m.conversation_id
        WHERE m.user_id = :uid
          AND m.status = 'ACTIVE'
          AND c.deleted_at IS NULL
        """)
    long sumUnread(@Param("uid") UUID userId);

    /** Active members currently muting the conversation — excluded from bell
     *  notifications (mute suppresses push but NOT the unread count). */
    @Query("""
        SELECT user_id FROM conversation_members
        WHERE conversation_id = :cid
          AND muted_until IS NOT NULL AND muted_until > LOCALTIMESTAMP
        """)
    List<UUID> findCurrentlyMutedIds(@Param("cid") UUID conversationId);

    /**
     * Peers across the viewer's ACTIVE 1:1 DIRECT threads — the messaging
     * signal for friend suggestions ("people you talk to"). One round-trip.
     */
    @Query("""
        SELECT DISTINCT other.user_id
        FROM conversation_members me
        JOIN conversations c ON c.id = me.conversation_id
        JOIN conversation_members other ON other.conversation_id = me.conversation_id
        WHERE me.user_id = :uid AND other.user_id <> :uid
          AND me.status = 'ACTIVE'
          AND other.status = 'ACTIVE'
          AND c.type = 'DIRECT'
        """)
    List<UUID> findDirectPeerIds(@Param("uid") UUID userId);

    /**
     * (coMemberId, sharedGroupCount) pairs over ACTIVE GROUP memberships,
     * most-shared first — the shared-community signal for friend
     * suggestions. Page it (big groups make this row set wide).
     */
    default List<Object[]> findGroupCoMemberCounts(UUID userId, Pageable pageable) {
        return findGroupCoMemberCountRows(userId, Paging.limit(pageable), Paging.offset(pageable));
    }

    @Query(value = """
        SELECT other.user_id, COUNT(other.conversation_id)
        FROM conversation_members me
        JOIN conversations c ON c.id = me.conversation_id
        JOIN conversation_members other ON other.conversation_id = me.conversation_id
        WHERE me.user_id = :uid AND other.user_id <> :uid
          AND me.status = 'ACTIVE'
          AND other.status = 'ACTIVE'
          AND c.type = 'GROUP'
        GROUP BY other.user_id
        ORDER BY COUNT(other.conversation_id) DESC
        LIMIT :limit OFFSET :offset
        """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> findGroupCoMemberCountRows(@Param("uid") UUID userId,
                                              @Param("limit") int limit, @Param("offset") long offset);
}
