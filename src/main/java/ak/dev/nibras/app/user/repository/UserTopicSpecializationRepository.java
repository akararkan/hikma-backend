package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.user.entity.UserTopicSpecialization;
import ak.dev.nibras.app.user.entity.UserTopicSpecializationId;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** Topic specializations of a profile. Owned by the profile: written by {@code UserProfileCascade}. */
public interface UserTopicSpecializationRepository
        extends JdbcRepo<UserTopicSpecialization, UserTopicSpecializationId> {

    /** {@code user_id} is the historical name of the profile-id column of this table. */
    @Query("SELECT * FROM user_topic_specializations WHERE user_id = ANY(:profileIds) ORDER BY display_order ASC")
    List<UserTopicSpecialization> findByProfileIds(@Param("profileIds") UUID[] profileIds);

    @Modifying
    @Query("DELETE FROM user_topic_specializations WHERE user_id = :profileId")
    int deleteByProfileId(@Param("profileId") UUID profileId);
}
