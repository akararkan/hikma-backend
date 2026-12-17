package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.user.entity.UserContact;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** Contact channels on a profile. Owned by the profile: written by {@code UserProfileCascade}, read by {@code UserProfileHydrator}. */
public interface UserContactRepository extends JdbcRepo<UserContact, UUID> {

    @Query("SELECT * FROM user_contacts WHERE profile_id = ANY(:profileIds)")
    List<UserContact> findByProfileIds(@Param("profileIds") UUID[] profileIds);

    @Query("SELECT id FROM user_contacts WHERE profile_id = :profileId")
    List<UUID> findIdsByProfileId(@Param("profileId") UUID profileId);

    @Modifying
    @Query("DELETE FROM user_contacts WHERE id = ANY(:ids)")
    int deleteByIds(@Param("ids") UUID[] ids);
}
