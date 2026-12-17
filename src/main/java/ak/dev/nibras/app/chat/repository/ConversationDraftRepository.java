package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.repository.query.Param;
import ak.dev.nibras.app.chat.entity.ConversationDraft;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConversationDraftRepository extends JdbcRepo<ConversationDraft, UUID> {

    Optional<ConversationDraft> findByUserIdAndConversationId(UUID userId, UUID conversationId);

    @Modifying
    @Query("DELETE FROM conversation_drafts WHERE user_id = :userId AND conversation_id = :conversationId")
    void deleteByUserIdAndConversationId(@Param("userId") UUID userId, @Param("conversationId") UUID conversationId);

    /** Whole-conversation purge (ConversationPurgeJob) only. */
    @Modifying
    @Query("DELETE FROM conversation_drafts WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
