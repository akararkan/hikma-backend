package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.HiddenMessage;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface HiddenMessageRepository extends JdbcRepo<HiddenMessage, HiddenMessage.Key> {

    @Query("SELECT EXISTS (SELECT 1 FROM hidden_messages WHERE user_id = :uid AND message_id = :mid)")
    boolean existsByUserIdAndMessageId(@Param("uid") UUID userId, @Param("mid") long messageId);

    /** The subset of these message ids the user has hidden ("deleted for me") —
     *  one query to filter a page in the read path. */
    default List<Long> findHiddenAmong(UUID userId, Collection<Long> messageIds) {
        return findHiddenAmongArr(userId, Sql.longs(messageIds));
    }

    @Query("SELECT message_id FROM hidden_messages WHERE user_id = :uid AND message_id = ANY(:ids)")
    List<Long> findHiddenAmongArr(@Param("uid") UUID userId, @Param("ids") Long[] messageIds);

    /** Drop every "delete for me" row on a message — used when it is deleted for
     *  everyone, so no orphaned per-user hide rows survive. */
    @Modifying
    @Query("DELETE FROM hidden_messages WHERE message_id = :mid")
    int deleteByMessageId(@Param("mid") long messageId);

    /** Whole-conversation purge (ConversationPurgeJob) only — same seq-scan
     *  trade-off as MessageStarRepository. */
    @Modifying
    @Query("DELETE FROM hidden_messages WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
