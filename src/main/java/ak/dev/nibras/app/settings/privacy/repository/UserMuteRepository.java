package ak.dev.nibras.app.settings.privacy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import org.springframework.data.jdbc.repository.query.Query;
import ak.dev.nibras.app.settings.privacy.entity.UserMute;
import ak.dev.nibras.app.settings.privacy.entity.UserMute.UserMuteId;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface UserMuteRepository extends JdbcRepo<UserMute, UserMuteId> {

    @Query("SELECT EXISTS (SELECT 1 FROM user_mutes WHERE muter_id = :muterId AND muted_id = :mutedId)")
        boolean existsByIdMuterIdAndIdMutedId(@Param("muterId") UUID muterId, @Param("mutedId") UUID mutedId);

    @Query("SELECT muted_id FROM user_mutes WHERE muter_id = :muterId")
        List<UUID> findMutedIds(@Param("muterId") UUID muterId);
}
