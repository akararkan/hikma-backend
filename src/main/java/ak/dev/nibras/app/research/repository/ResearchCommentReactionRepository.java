package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import java.util.List;
import java.util.Collection;
import ak.dev.nibras.app.research.entity.ResearchCommentReaction;
import ak.dev.nibras.app.research.entity.ResearchCommentReactionId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ResearchCommentReactionRepository
        extends JdbcRepo<ResearchCommentReaction, ResearchCommentReactionId> {

    @Query("SELECT * FROM research_comment_likes WHERE comment_id = :commentId AND user_id = :userId")
    Optional<ResearchCommentReaction> findByCommentIdAndUserId(@Param("commentId") UUID commentId,
                                                               @Param("userId") UUID userId);

    /**
     * Batch variant for comment pages — ONE query for the viewer's reactions
     * across a whole page instead of one point read per comment (mirrors
     * AnswerReactionRepository.findMyReactionsForAnswers).
     */
    default java.util.List<ResearchCommentReaction> findMyReactionsForComments(
            UUID userId, java.util.Collection<UUID> commentIds) {
        return findMyReactionsForCommentsArr(userId, Sql.uuids(commentIds));
    }

    @Query("SELECT * FROM research_comment_likes WHERE user_id = :userId AND comment_id = ANY(:commentIds)")
    java.util.List<ResearchCommentReaction> findMyReactionsForCommentsArr(@Param("userId") UUID userId,
                                                                          @Param("commentIds") UUID[] commentIds);

    @Query("SELECT EXISTS (SELECT 1 FROM research_comment_likes WHERE comment_id = :commentId AND user_id = :userId)")
    boolean existsByCommentIdAndUserId(@Param("commentId") UUID commentId, @Param("userId") UUID userId);

    /** Bulk-purge reactions when the comment is soft-deleted — mirrors PostCommentReactionRepository.deleteAllByCommentId. */
    @Modifying
    @Query("DELETE FROM research_comment_likes WHERE comment_id = :commentId")
    int deleteAllByCommentId(@Param("commentId") UUID commentId);
}
