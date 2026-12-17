package ak.dev.nibras.app.settings.notification.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.jdbc.repository.query.Modifying;
import ak.dev.nibras.app.settings.notification.entity.PushToken;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PushTokenRepository extends JdbcRepo<PushToken, UUID> {

    List<PushToken> findByUserId(UUID userId);

    Optional<PushToken> findByToken(String token);

    @Modifying
        @Query("DELETE FROM push_tokens WHERE token = :token")
        long deleteByToken(@Param("token") String token);

    @Modifying
        @Query("DELETE FROM push_tokens WHERE sid = :sid")
        void deleteBySid(@Param("sid") UUID sid);

    @Modifying
        @Query("DELETE FROM push_tokens WHERE id = :id AND user_id = :userId")
        void deleteOwned(@Param("id") UUID id, @Param("userId") UUID userId);
}
