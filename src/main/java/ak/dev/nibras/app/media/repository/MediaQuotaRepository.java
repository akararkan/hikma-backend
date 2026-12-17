package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.media.entity.MediaQuota;
import ak.dev.nibras.app.user.enums.Role;
import org.springframework.stereotype.Repository;

@Repository
public interface MediaQuotaRepository extends JdbcRepo<MediaQuota, Role> {
}
