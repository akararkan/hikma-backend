package ak.dev.nibras.app.knowledge.repository;

import ak.dev.nibras.app.common.jdbc.JdbcRepo;
import ak.dev.nibras.app.knowledge.entity.Topic;
import org.springframework.stereotype.Repository;

@Repository
public interface TopicRepository extends JdbcRepo<Topic, Integer> {}
