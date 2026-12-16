package ak.dev.nibras.app.post.cassandra.repository;

import ak.dev.nibras.app.post.cassandra.entity.HashtagCounterEntity;
import org.springframework.data.cassandra.repository.CassandraRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface HashtagCounterRepository extends CassandraRepository<HashtagCounterEntity, String> {}
