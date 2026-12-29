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

    Optional<PushToken> findByTokenHash(String tokenHash);

    /** The device row of a provider token, found through its hash (index {@code uq_push_tokens_token_hash}). */
    default Optional<PushToken> findByToken(String token) {
        return findByTokenHash(PushToken.hashOf(token));
    }

    @Modifying
    @Query("DELETE FROM push_tokens WHERE token_hash = :tokenHash")
    long deleteByTokenHash(@Param("tokenHash") String tokenHash);

    default long deleteByToken(String token) {
        return deleteByTokenHash(PushToken.hashOf(token));
    }

    @Modifying
    @Query("DELETE FROM push_tokens WHERE sid = :sid")
    void deleteBySid(@Param("sid") UUID sid);

    @Modifying
    @Query("DELETE FROM push_tokens WHERE id = :id AND user_id = :userId")
    void deleteOwned(@Param("id") UUID id, @Param("userId") UUID userId);
}
