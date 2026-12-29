package ak.dev.nibras.app.post.cassandra.schema;

import com.datastax.oss.driver.api.core.CqlSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Adds the create-flow columns to existing keyspaces ({@code schema-action: create_if_not_exists} never ALTERs a table):
 * {@code posts_by_id.layout_json} and the story display choices. Idempotent; an already-present column just logs.
 * Same pattern as {@link PostThumbnailSchemaUpgrade}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CreateFlowSchemaUpgrade {

    private final CqlSession session;

    @Value("${spring.cassandra.keyspace-name:irc_keyspace}")
    private String keyspace;

    @EventListener(ApplicationReadyEvent.class)
    public void upgrade() {
        addColumn("posts_by_id", "layout_json", "text");
        addColumn("stories_by_author", "fit_mode", "text");
        addColumn("stories_by_author", "focal_x", "double");
        addColumn("stories_by_author", "focal_y", "double");
        addColumn("stories_by_author", "alt_text", "text");
    }

    private void addColumn(String table, String column, String type) {
        try {
            session.execute("ALTER TABLE %s.%s ADD %s %s".formatted(keyspace, table, column, type));
            log.info("[CREATE-SCHEMA] added {}.{}", table, column);
        } catch (Exception ex) {
            log.debug("[CREATE-SCHEMA] {}.{} not added ({})", table, column, ex.getMessage());
        }
    }
}
