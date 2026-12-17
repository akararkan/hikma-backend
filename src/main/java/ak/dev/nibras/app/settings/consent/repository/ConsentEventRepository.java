package ak.dev.nibras.app.settings.consent.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.consent.entity.ConsentEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface ConsentEventRepository extends JdbcRepo<ConsentEvent, UUID> {

    Page<ConsentEvent> findByUserIdOrderByOccurredAtDesc(UUID userId, Pageable pageable);

    Optional<ConsentEvent> findFirstByUserIdAndScopeOrderByOccurredAtDesc(UUID userId, String scope);
}
