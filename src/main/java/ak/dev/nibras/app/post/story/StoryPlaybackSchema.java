package ak.dev.nibras.app.post.story;

import com.datastax.oss.driver.api.core.CqlSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The story playback columns on the existing tables ({@code schema-action: create_if_not_exists} never ALTERs a table), and the
 * one-time background index of stories created before the tray index existed. Idempotent; same pattern as
 * {@code CreateFlowSchemaUpgrade}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StoryPlaybackSchema {

    private final CqlSession session;
    private final StoryActiveIndex index;
    private final StoryPlaybackProperties props;

    @Value("${spring.cassandra.keyspace-name:irc_keyspace}")
    private String keyspace;

    @EventListener(ApplicationReadyEvent.class)
    public void upgrade() {
        addColumn("stories_by_author", "reply_policy", "text");
        addColumn("stories_by_author", "allow_save", "boolean");
        addColumn("story_lookup", "reply_policy", "text");
        addColumn("story_lookup", "allow_save", "boolean");
        if (props.isBackfillOnStart()) {
            Thread t = new Thread(() -> log.info("[STORY-INDEX] backfill indexed {} authors", index.backfill()), "story-index-backfill");
            t.setDaemon(true);
            t.start();
        }
    }

    private void addColumn(String table, String column, String type) {
        try {
            session.execute("ALTER TABLE %s.%s ADD %s %s".formatted(keyspace, table, column, type));
            log.info("[STORY-SCHEMA] added {}.{}", table, column);
        } catch (Exception ex) {
            log.debug("[STORY-SCHEMA] {}.{} not added ({})", table, column, ex.getMessage());
        }
    }
}
