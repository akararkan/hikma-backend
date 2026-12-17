package ak.dev.nibras.app.settings.discovery.qr.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.discovery.qr.entity.QrToken;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface QrTokenRepository extends JdbcRepo<QrToken, UUID> {

    Optional<QrToken> findByUserId(UUID userId);

    Optional<QrToken> findByOpaqueToken(String opaqueToken);
}
