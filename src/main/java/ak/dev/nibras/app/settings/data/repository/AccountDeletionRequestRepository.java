package ak.dev.nibras.app.settings.data.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.data.entity.AccountDeletionRequest;
import ak.dev.nibras.app.settings.data.enums.DeletionStatus;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AccountDeletionRequestRepository
        extends JdbcRepo<AccountDeletionRequest, UUID> {

    Optional<AccountDeletionRequest> findFirstByUserIdAndStatus(UUID userId, DeletionStatus status);

    List<AccountDeletionRequest> findByStatusAndPurgeAfterBefore(DeletionStatus status, LocalDateTime cutoff);

    Optional<AccountDeletionRequest> findFirstByUserIdOrderByRequestedAtDesc(UUID userId);

    long countByStatus(DeletionStatus status);
}
