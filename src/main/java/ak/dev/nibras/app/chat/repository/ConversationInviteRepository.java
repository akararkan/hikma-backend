package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.ConversationInvite;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConversationInviteRepository extends JdbcRepo<ConversationInvite, UUID> {

    Optional<ConversationInvite> findByTokenHash(String tokenHash);

    List<ConversationInvite> findByConversationIdAndRevokedFalse(UUID conversationId);

    /**
     * Atomically consume one use iff the link is still usable (not revoked, not
     * expired, under {@code maxUses}). Returns rows affected: 1 = consumed,
     * 0 = the link was exhausted/expired/revoked (join must be rejected). This
     * closes the check-then-increment race that {@code isUsable()} alone leaves open.
     */
    @Modifying
    @Query("""
        UPDATE conversation_invites SET use_count = use_count + 1
         WHERE id = :id
           AND revoked = false
           AND (expires_at IS NULL OR expires_at > LOCALTIMESTAMP)
           AND (max_uses IS NULL OR use_count < max_uses)
        """)
    int consumeUse(@Param("id") UUID id);

    @Modifying
    @Query("UPDATE conversation_invites SET revoked = true WHERE conversation_id = :cid AND revoked = false")
    void revokeAllForConversation(@Param("cid") UUID conversationId);

    /** Whole-conversation purge (ConversationPurgeJob) only — hard delete, unlike
     *  the soft {@link #revokeAllForConversation} the leave/kick paths use. */
    @Modifying
    @Query("DELETE FROM conversation_invites WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
