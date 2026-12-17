package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.ConversationPin;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConversationPinRepository extends JdbcRepo<ConversationPin, UUID> {

    Optional<ConversationPin> findByConversationIdAndMessageId(UUID conversationId, long messageId);

    /** Pinned messages of a conversation, newest pin first. */
    List<ConversationPin> findByConversationIdOrderByPinnedAtDesc(UUID conversationId);

    long countByConversationId(UUID conversationId);

    @Modifying
    @Query("DELETE FROM conversation_pins WHERE conversation_id = :cid AND message_id = :mid")
    int deletePin(@Param("cid") UUID conversationId, @Param("mid") long messageId);

    /** Whole-conversation purge (ConversationPurgeJob) only. */
    @Modifying
    @Query("DELETE FROM conversation_pins WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
