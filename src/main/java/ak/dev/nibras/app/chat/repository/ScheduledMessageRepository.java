package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.ScheduledMessage;
import ak.dev.nibras.app.chat.enums.ScheduledMessageStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface ScheduledMessageRepository extends JdbcRepo<ScheduledMessage, UUID> {

    /** Due, still-pending scheduled messages — the scheduler's poll query. */
    List<ScheduledMessage> findByStatusAndScheduledAtLessThanEqualOrderByScheduledAtAsc(
            ScheduledMessageStatus status, LocalDateTime cutoff, Pageable pageable);

    /** A user's pending scheduled messages in a conversation (the "Scheduled" tray). */
    List<ScheduledMessage> findByConversationIdAndSenderIdAndStatusOrderByScheduledAtAsc(
            UUID conversationId, UUID senderId, ScheduledMessageStatus status);

    /** BF1: all of a user's pending scheduled messages, across conversations. */
    List<ScheduledMessage> findBySenderIdAndStatusOrderByScheduledAtAsc(UUID senderId, ScheduledMessageStatus status);

    /** BF1: the per-user pending cap. */
    long countBySenderIdAndStatus(UUID senderId, ScheduledMessageStatus status);

    /** Whole-conversation purge (ConversationPurgeJob) only — a queued send-later
     *  into a purged thread must die with it, not fire into a 404. */
    @Modifying
    @Query("DELETE FROM scheduled_messages WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);

    /** Retire veto: a DM with a queued send-later is not "fully walked away
     *  from" — retiring it would strand the send as an invisible FAILURE. */
    boolean existsByConversationIdAndStatus(UUID conversationId, ScheduledMessageStatus status);
}
