package ak.dev.nibras.app.research.repository;

import ak.dev.nibras.app.research.entity.ResearchSource;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface ResearchSourceRepository extends JpaRepository<ResearchSource, UUID> {

    List<ResearchSource> findByResearchIdOrderByDisplayOrderAsc(UUID researchId);

    void deleteAllByResearchId(UUID researchId);
}
