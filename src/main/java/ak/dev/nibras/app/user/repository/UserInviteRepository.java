package ak.dev.nibras.app.user.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.user.entity.UserInvite;

import java.util.Optional;
import java.util.UUID;

public interface UserInviteRepository extends JdbcRepo<UserInvite, UUID> {

    Optional<UserInvite> findByToken(String token);
}
