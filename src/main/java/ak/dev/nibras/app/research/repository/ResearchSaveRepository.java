package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.common.jdbc.Paging;
import ak.dev.nibras.app.common.jdbc.Sql;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchSave;
import ak.dev.nibras.app.research.entity.ResearchSaveId;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;


import java.util.List;
import java.util.Set;
import java.util.UUID;

@Repository
public interface ResearchSaveRepository extends JdbcRepo<ResearchSave, ResearchSaveId> {

    boolean existsById(ResearchSaveId id);

    /** All saved researches for a user (their "library") */
    default Page<ResearchSave> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable) {
        return Paging.of(pageable,
                findByUserIdRows(userId, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByUserId(userId));
    }

    @Query("SELECT * FROM research_saves WHERE user_id = :userId ORDER BY created_at DESC LIMIT :limit OFFSET :offset")
    List<ResearchSave> findByUserIdRows(@Param("userId") UUID userId,
                                        @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM research_saves WHERE user_id = :userId")
    long countByUserId(@Param("userId") UUID userId);

    /** Saved researches filtered by collection name */
    default Page<ResearchSave> findByUserIdAndCollectionNameOrderByCreatedAtDesc(
            UUID userId, String collectionName, Pageable pageable) {
        return Paging.of(pageable,
                findByUserIdAndCollectionRows(userId, collectionName, Paging.limit(pageable), Paging.offset(pageable)),
                () -> countByUserIdAndCollection(userId, collectionName));
    }

    @Query("""
        SELECT * FROM research_saves
        WHERE user_id = :userId AND collection_name = :collectionName
        ORDER BY created_at DESC
        LIMIT :limit OFFSET :offset
        """)
    List<ResearchSave> findByUserIdAndCollectionRows(@Param("userId") UUID userId,
                                                     @Param("collectionName") String collectionName,
                                                     @Param("limit") int limit, @Param("offset") long offset);

    @Query("SELECT COUNT(*) FROM research_saves WHERE user_id = :userId AND collection_name = :collectionName")
    long countByUserIdAndCollection(@Param("userId") UUID userId, @Param("collectionName") String collectionName);

    /** All distinct collection names for a user — for building the collections sidebar */
    @Query("""
        SELECT DISTINCT collection_name FROM research_saves
        WHERE user_id = :userId
        ORDER BY collection_name ASC
    """)
    List<String> findDistinctCollectionNamesByUserId(@Param("userId") UUID userId);

    /** Batch lookup so feed renders can mark currentUserSaved per research without N+1 round trips. */
    default Set<UUID> findSavedResearchIds(UUID userId, List<UUID> researchIds) {
        return new java.util.HashSet<>(findSavedResearchIdsArr(userId, Sql.uuids(researchIds)));
    }

    @Query("SELECT research_id FROM research_saves WHERE user_id = :userId AND research_id = ANY(:researchIds)")
    List<UUID> findSavedResearchIdsArr(@Param("userId") UUID userId, @Param("researchIds") UUID[] researchIds);

    @Query("SELECT COUNT(*) FROM research_saves WHERE research_id = :researchId")
    long countByResearchId(@Param("researchId") UUID researchId);

    @Modifying
    @Query("""
        UPDATE research_saves SET collection_name = :newName
        WHERE user_id = :userId AND collection_name = :oldName
        """)
    int renameCollection(@Param("userId") UUID userId,
                         @Param("oldName") String oldName,
                         @Param("newName") String newName);

    /** Cascade purge — used when the parent research is hard-deleted. */
    @Modifying
    @Query("DELETE FROM research_saves WHERE research_id = :researchId")
    int deleteAllByResearchId(@Param("researchId") UUID researchId);

    /** All user IDs that have saved this research — needed to clean their Cassandra save lists. */
    @Query("SELECT user_id FROM research_saves WHERE research_id = :researchId")
    List<UUID> findUserIdsByResearchId(@Param("researchId") UUID researchId);
}
