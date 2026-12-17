package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.media.entity.UploadSession;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface UploadSessionRepository extends JdbcRepo<UploadSession, UUID> {

    Optional<UploadSession> findByIdAndOwnerId(UUID id, UUID ownerId);

    long countByOwnerId(UUID ownerId);

    List<UploadSession> findByExpiresAtBefore(Instant cutoff);
}
