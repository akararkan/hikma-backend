package ak.dev.nibras.app.settings.privacy.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.settings.privacy.entity.PrivacyList;
import ak.dev.nibras.app.settings.privacy.enums.PrivacyListType;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface PrivacyListRepository extends JdbcRepo<PrivacyList, UUID> {

    List<PrivacyList> findByOwnerIdOrderByCreatedAtDesc(UUID ownerId);

    List<PrivacyList> findByOwnerIdAndType(UUID ownerId, PrivacyListType type);
}
