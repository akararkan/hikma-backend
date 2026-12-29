package ak.dev.nibras.app.post.cassandra.schema;

import com.datastax.oss.driver.api.core.CqlSession;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Edit / delete own posts (docs/post-actions/): the additive Cassandra columns and the per-owner "Recently deleted" index.
 *
 * <p>Every column is nullable and NULL means "never happened" (an unedited, undeleted post), so no row is back-filled and
 * older readers that do not know the columns are unaffected. Same idempotent {@code ensureColumn} pattern as
 * {@link ModerationSchemaInitializer}; it runs while the context starts, before any request can read the new columns.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostActionsSchemaInitializer {

    private final CqlSession session;

    @Value("${spring.cassandra.keyspace-name:irc_keyspace}")
    private String keyspace;

    @PostConstruct
    public void upgrade() {
        ensureColumn("posts_by_id", "version", "bigint");
        ensureColumn("posts_by_id", "edited_at", "timestamp");
        ensureColumn("posts_by_id", "deleted_at", "timestamp");
        ensureColumn("posts_by_id", "purge_after", "timestamp");
        ensureColumn("posts_by_id", "status_before_delete", "text");
        ensureColumn("posts_by_id", "moderator_hold", "boolean");
        // comments + replies: the "Edited <time>" label (the old is_edited flag stays)
        ensureColumn("comments_by_post", "edited_at", "timestamp");
        ensureColumn("replies_by_comment", "edited_at", "timestamp");
        ensureColumn("comment_lookup", "edited_at", "timestamp");
        try {
            session.execute("""
                    CREATE TABLE IF NOT EXISTS %s.posts_deleted_by_author (
                        author_id     uuid,
                        deleted_at    timestamp,
                        post_id       uuid,
                        post_type     text,
                        thumbnail_url text,
                        purge_after   timestamp,
                        PRIMARY KEY ((author_id), deleted_at, post_id)
                    ) WITH CLUSTERING ORDER BY (deleted_at DESC, post_id DESC)""".formatted(keyspace));
        } catch (Exception e) {
            log.warn("[POST-ACTIONS-CASSANDRA] could not create posts_deleted_by_author: {}", e.getMessage());
        }
    }

    private void ensureColumn(String table, String column, String cqlType) {
        try {
            if (!columnExists(table, column)) {
                session.execute("ALTER TABLE " + keyspace + "." + table + " ADD " + column + " " + cqlType);
                log.info("[POST-ACTIONS-CASSANDRA] added {}.{} ({})", table, column, cqlType);
            }
        } catch (Exception e) {
            log.warn("[POST-ACTIONS-CASSANDRA] could not ensure column {}.{}: {}", table, column, e.getMessage());
        }
    }

    private boolean columnExists(String table, String column) {
        return session.execute(
                "SELECT column_name FROM system_schema.columns WHERE keyspace_name = ? AND table_name = ? AND column_name = ?",
                keyspace, table, column).one() != null;
    }
}
