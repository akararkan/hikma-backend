package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.ObjectArrayRowMapper;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchReaction;
import ak.dev.nibras.app.research.entity.ResearchReactionId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public interface ResearchReactionRepository extends JdbcRepo<ResearchReaction, ResearchReactionId> {

    boolean existsById(ResearchReactionId id);

    /** Cascade purge — used when the parent research is hard-deleted. */
    @Modifying
    @Query("DELETE FROM research_reactions WHERE research_id = :researchId")
    int deleteAllByResearchId(@Param("researchId") UUID researchId);

    /** Reaction breakdown for a research: [ReactionType, count] */
    @Query(value = """
        SELECT reaction_type, COUNT(*)
        FROM research_reactions
        WHERE research_id = :researchId
        GROUP BY reaction_type
    """, rowMapperClass = ObjectArrayRowMapper.class)
    List<Object[]> countByResearchGroupedByType(@Param("researchId") UUID researchId);

    @Query("SELECT COUNT(*) FROM research_reactions WHERE research_id = :researchId")
    long countByResearchId(@Param("researchId") UUID researchId);

    /**
     * Batch lookup so feed renders can mark {@code currentUserReacted} per
     * research without N+1 round trips over the lazy {@code r.getReactions()}
     * collection. Returns the set of research IDs in {@code researchIds} that
     * the viewer has reacted to. Single LIKE reaction model — no per-type
     * distinction needed.
     */
    default Set<UUID> findReactedResearchIds(UUID userId, List<UUID> researchIds) {
        return new java.util.HashSet<>(findReactedResearchIdsArr(userId, Sql.uuids(researchIds)));
    }

    @Query("SELECT research_id FROM research_reactions WHERE user_id = :userId AND research_id = ANY(:researchIds)")
    List<UUID> findReactedResearchIdsArr(@Param("userId") UUID userId, @Param("researchIds") UUID[] researchIds);
}
