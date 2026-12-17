package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.util.List;
import java.time.LocalDateTime;
import ak.dev.nibras.app.chat.entity.MessageRequest;
import ak.dev.nibras.app.chat.enums.MessageRequestStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface MessageRequestRepository extends JdbcRepo<MessageRequest, UUID> {

    Optional<MessageRequest> findByRecipientIdAndRequesterId(UUID recipientId, UUID requesterId);

    Optional<MessageRequest> findByConversationId(UUID conversationId);

    default Page<MessageRequest> findInbox(UUID recipientId, MessageRequestStatus status, Pageable pageable) {
        return Paging.of(pageable,
                findInboxRows(recipientId, status, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByRecipientIdAndStatus(recipientId, status));
    }

    @Query("""
        SELECT * FROM message_requests
        WHERE recipient_id = :uid AND status = :status
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<MessageRequest> findInboxRows(@Param("uid") UUID recipientId,
                                       @Param("status") MessageRequestStatus status,
                                       @Param("limit") int limit, @Param("offset") long offset);

    long countByRecipientIdAndStatus(UUID recipientId, MessageRequestStatus status);

    @Modifying
    @Query("UPDATE message_requests SET message_count = message_count + 1 WHERE id = :id")
    void incrementMessageCount(@Param("id") UUID id);

    // ── Admin quarantine stats ────────────────────────────────────────────

    long countByStatus(ak.dev.nibras.app.chat.enums.MessageRequestStatus status);

    /** All-time totals per status in one scan (admin funnel). */
    @Query(value = "SELECT status, COUNT(*) FROM message_requests GROUP BY status",
           rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countGroupedByStatus();

    @Query(value = """
        SELECT status, COUNT(*) FROM message_requests
        WHERE created_at >= :from AND created_at <= :to
        GROUP BY status
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> countByStatusBetween(@Param("from") java.time.LocalDateTime from,
                                                  @Param("to") java.time.LocalDateTime to);

    /** Spam signal: requesters BLOCKED by many distinct recipients. */
    @Query(value = """
        SELECT r.requester_id, COUNT(DISTINCT r.recipient_id) AS blocked_by
        FROM message_requests r
        WHERE CAST(r.status AS text) = 'BLOCKED'
        GROUP BY r.requester_id
        ORDER BY blocked_by DESC
        LIMIT :limit
        """, rowMapperClass = ObjectArrayRowMapper.class)
    java.util.List<Object[]> topBlockedRequesters(@Param("limit") int limit);

    /** Whole-conversation purge (ConversationPurgeJob) only. */
    @Modifying
    @Query("DELETE FROM message_requests WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
