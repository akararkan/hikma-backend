package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.research.entity.ResearchView;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Repository
public interface ResearchViewRepository extends JdbcRepo<ResearchView, ResearchView.ResearchViewId> {

    /**
     * Atomic claim-this-pair-or-skip primitive — see
     * {@code PostViewRepository.tryRecord} for the contract.
     */
    @Modifying
    @Transactional
    @Query(value = """
        INSERT INTO research_views (research_id, user_id, first_viewed_at)
        VALUES (:researchId, :userId, NOW())
        ON CONFLICT (research_id, user_id) DO NOTHING
        """)
    int tryRecord(@Param("researchId") UUID researchId, @Param("userId") UUID userId);
}
