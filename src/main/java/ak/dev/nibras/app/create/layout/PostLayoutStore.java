package ak.dev.nibras.app.create.layout;

import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Writes {@code posts_by_id.layout_json} with a targeted {@code UPDATE} of that one column. Never a full-row save: a post
 * that moderation flips to PUBLISHED at the same moment must not be rolled back by a stale copy.
 */
@Component
public class PostLayoutStore {

    private final CassandraOperations cassandra;

    public PostLayoutStore(CassandraOperations cassandra) { this.cassandra = cassandra; }

    public void write(UUID postId, String layoutJson) {
        cassandra.getCqlOperations().execute(
                "UPDATE posts_by_id SET layout_json = ?, updated_at = ? WHERE id = ?", layoutJson, Instant.now(), postId);
    }
}
