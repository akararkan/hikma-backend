package ak.dev.nibras.app.chat.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.chat.entity.MessageStar;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface MessageStarRepository extends JdbcRepo<MessageStar, UUID> {

    Optional<MessageStar> findByUserIdAndMessageId(UUID userId, long messageId);

    Page<MessageStar> findByUserIdOrderByStarredAtDesc(UUID userId, Pageable pageable);

    @Modifying
    @Query("DELETE FROM message_stars WHERE user_id = :uid AND message_id = :mid")
    int deleteStar(@Param("uid") UUID userId, @Param("mid") long messageId);

    /** Drop every star on a message — used when it is deleted for everyone, so no
     *  orphaned star rows survive and no tombstone renders {@code starred:true}. */
    @Modifying
    @Query("DELETE FROM message_stars WHERE message_id = :mid")
    int deleteByMessageId(@Param("mid") long messageId);

    /** Which of these message ids the user has starred — one query to flag a page. */
    default List<Long> findStarredAmong(UUID userId, Collection<Long> messageIds) {
        return findStarredAmongArr(userId, Sql.longs(messageIds));
    }

    @Query("SELECT message_id FROM message_stars WHERE user_id = :uid AND message_id = ANY(:ids)")
    List<Long> findStarredAmongArr(@Param("uid") UUID userId, @Param("ids") Long[] messageIds);

    /** Whole-conversation purge (ConversationPurgeJob) only. No conversation_id
     *  index exists — a seq scan over a personal-bookmarks-sized table, in a
     *  nightly job, is the cheaper deal than another index on the hot path. */
    @Modifying
    @Query("DELETE FROM message_stars WHERE conversation_id = :cid")
    int deleteAllForConversation(@Param("cid") UUID conversationId);
}
