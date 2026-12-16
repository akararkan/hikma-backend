package ak.dev.nibras.app.post.cassandra.repository;

import ak.dev.nibras.app.post.cassandra.entity.NotificationLookupEntity;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public interface NotificationLookupRepository extends CassandraRepository<NotificationLookupEntity, UUID> {}
