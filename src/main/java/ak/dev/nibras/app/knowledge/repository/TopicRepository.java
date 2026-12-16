package ak.dev.nibras.app.knowledge.repository;

import ak.dev.nibras.app.knowledge.entity.Topic;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface TopicRepository extends JpaRepository<Topic, Integer> {}
