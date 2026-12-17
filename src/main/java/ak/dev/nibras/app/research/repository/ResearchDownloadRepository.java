package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchDownload;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface ResearchDownloadRepository extends JdbcRepo<ResearchDownload, UUID> {

    long countByResearchId(UUID researchId);

    /** Cascade purge — used when the parent research is hard-deleted. */
    @Modifying
    @Query("DELETE FROM research_downloads WHERE research_id = :researchId")
    int deleteAllByResearchId(@Param("researchId") UUID researchId);
}
