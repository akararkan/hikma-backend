package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.user.entity.UserAttachment;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** Files attached to a profile. Owned by the profile: written by {@code UserProfileCascade}, read by {@code UserProfileHydrator}. */
public interface UserAttachmentRepository extends JdbcRepo<UserAttachment, UUID> {

    @Query("SELECT * FROM user_attachments WHERE profile_id = ANY(:profileIds)")
    List<UserAttachment> findByProfileIds(@Param("profileIds") UUID[] profileIds);

    @Query("SELECT id FROM user_attachments WHERE profile_id = :profileId")
    List<UUID> findIdsByProfileId(@Param("profileId") UUID profileId);

    @Modifying
    @Query("DELETE FROM user_attachments WHERE id = ANY(:ids)")
    int deleteByIds(@Param("ids") UUID[] ids);
}
