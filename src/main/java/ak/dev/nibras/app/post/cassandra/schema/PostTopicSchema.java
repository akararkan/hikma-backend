package ak.dev.nibras.app.post.cassandra.schema;

import com.datastax.oss.driver.api.core.CqlSession;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Files posts under topics: the {@code topic_id} column on {@code posts_by_id}
 * and the {@code posts_by_topic} index — one partition per topic, newest first,
 * which is the Cassandra form of an index on {@code (topic_id, created_at, id)}.
 *
 * <p>Runs while the context starts (not on ApplicationReadyEvent like the older
 * upgrades), so no request can read or write the new column before it exists.
 * Both statements are idempotent.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostTopicSchema {

    private final CqlSession session;

    @Value("${spring.cassandra.keyspace-name:irc_keyspace}")
    private String keyspace;

    @PostConstruct
    void upgrade() {
        try {
            session.execute("ALTER TABLE %s.posts_by_id ADD topic_id int".formatted(keyspace));
            log.info("[POST-SCHEMA] added posts_by_id.topic_id");
        } catch (Exception ex) {
            log.debug("[POST-SCHEMA] posts_by_id.topic_id not added ({})", ex.getMessage());
        }
        session.execute("""
                CREATE TABLE IF NOT EXISTS %s.posts_by_topic (
                    topic_id   int,
                    created_at timestamp,
                    post_id    uuid,
                    author_id  uuid,
                    post_type  text,
                    PRIMARY KEY ((topic_id), created_at, post_id)
                ) WITH CLUSTERING ORDER BY (created_at DESC, post_id DESC)""".formatted(keyspace));
    }
}
