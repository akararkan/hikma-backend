package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchContributor;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ResearchContributorRepository
        extends JdbcRepo<ResearchContributor, UUID> {

    List<ResearchContributor> findByResearchIdOrderByDisplayOrderAsc(UUID researchId);

    Optional<ResearchContributor> findByResearchIdAndUserId(UUID researchId, UUID userId);

    boolean existsByResearchIdAndUserId(UUID researchId, UUID userId);

    long countByResearchId(UUID researchId);

    @Modifying
    @Query("DELETE FROM research_contributors WHERE research_id = :researchId")
    void deleteAllByResearchId(@Param("researchId") UUID researchId);

    @Modifying
    @Query("DELETE FROM research_contributors WHERE research_id = :researchId AND user_id = :userId")
    int deleteByResearchIdAndUserId(@Param("researchId") UUID researchId,
                                    @Param("userId") UUID userId);

    /** All researches a given user is listed as a contributor on. */
    @Query("SELECT * FROM research_contributors WHERE user_id = :userId ORDER BY created_at DESC")
    List<ResearchContributor> findByUserId(@Param("userId") UUID userId);

    @Query("SELECT * FROM research_contributors WHERE research_id = ANY(:researchIds) ORDER BY display_order ASC")
    List<ResearchContributor> findByResearchIds(@Param("researchIds") UUID[] researchIds);
}
