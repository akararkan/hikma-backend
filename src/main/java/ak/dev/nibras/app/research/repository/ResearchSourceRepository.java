package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.repository.query.Param;
import ak.dev.nibras.app.research.entity.ResearchSource;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ResearchSourceRepository extends JdbcRepo<ResearchSource, UUID> {

    List<ResearchSource> findByResearchIdOrderByDisplayOrderAsc(UUID researchId);

    @Modifying
    @Query("DELETE FROM research_sources WHERE research_id = :researchId")
    void deleteAllByResearchId(@Param("researchId") UUID researchId);

    @Query("SELECT * FROM research_sources WHERE research_id = ANY(:researchIds) ORDER BY display_order ASC")
    List<ResearchSource> findByResearchIds(@Param("researchIds") UUID[] researchIds);
}
