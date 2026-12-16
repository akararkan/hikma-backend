package ak.dev.nibras.app.media.repository;

import ak.dev.nibras.app.media.entity.MediaQuota;
import ak.dev.nibras.app.user.enums.Role;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface MediaQuotaRepository extends JpaRepository<MediaQuota, Role> {
}
