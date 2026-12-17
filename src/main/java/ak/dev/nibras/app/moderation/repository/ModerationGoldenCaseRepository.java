package ak.dev.nibras.app.moderation.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.moderation.entity.ModerationGoldenCase;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ModerationGoldenCaseRepository extends JdbcRepo<ModerationGoldenCase, UUID> {

    Optional<ModerationGoldenCase> findByTextHash(String textHash);

    Page<ModerationGoldenCase> findAllByOrderByAddedAtDesc(Pageable pageable);
}
