package ak.dev.nibras.app.feed.store;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/** Which reaction a person chose ({@code post_reaction_types}); the like itself and its counter live in Cassandra. */
@Component
public class ReactionTypeStore {

    private final NamedParameterJdbcTemplate jdbc;

    public ReactionTypeStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void set(UUID postId, UUID userId, String type) {
        jdbc.update("""
                INSERT INTO post_reaction_types (post_id, user_id, reaction_type, updated_at) VALUES (:p, :u, :t, :now)
                ON CONFLICT (post_id, user_id) DO UPDATE SET reaction_type = :t, updated_at = :now
                """, new MapSqlParameterSource("p", postId).addValue("u", userId).addValue("t", type).addValue("now", Db.ts(Instant.now())));
    }

    public void clear(UUID postId, UUID userId) {
        jdbc.update("DELETE FROM post_reaction_types WHERE post_id = :p AND user_id = :u",
                new MapSqlParameterSource("p", postId).addValue("u", userId));
    }

    /** The viewer's own reaction type per post. A like with no stored type is a plain LIKE. */
    public Map<UUID, String> forViewer(UUID userId, Collection<UUID> postIds) {
        if (postIds == null || postIds.isEmpty()) return Map.of();
        Map<UUID, String> out = new HashMap<>();
        jdbc.query("SELECT post_id, reaction_type FROM post_reaction_types WHERE user_id = :u AND post_id = ANY(:p)",
                new MapSqlParameterSource("u", userId).addValue("p", uuids(postIds)),
                rs -> { out.put(Db.uuid(rs, "post_id"), rs.getString("reaction_type")); });
        return out;
    }

    /** Up to three most-used reaction types per post, most popular first. {@code LIKE} counts the untyped likes too only if typed. */
    public Map<UUID, List<String>> topTypes(Collection<UUID> postIds) {
        if (postIds == null || postIds.isEmpty()) return Map.of();
        Map<UUID, List<String>> out = new HashMap<>();
        jdbc.query("""
                SELECT post_id, reaction_type, COUNT(*) AS n FROM post_reaction_types WHERE post_id = ANY(:p)
                 GROUP BY post_id, reaction_type ORDER BY post_id, n DESC
                """, new MapSqlParameterSource("p", uuids(postIds)), rs -> {
            List<String> l = out.computeIfAbsent(Db.uuid(rs, "post_id"), k -> new ArrayList<>());
            if (l.size() < 3) l.add(rs.getString("reaction_type"));
        });
        return out;
    }

    public Map<UUID, String> typesOfPost(UUID postId) {
        Map<UUID, String> out = new HashMap<>();
        jdbc.query("SELECT user_id, reaction_type FROM post_reaction_types WHERE post_id = :p",
                new MapSqlParameterSource("p", postId), rs -> { out.put(Db.uuid(rs, "user_id"), rs.getString("reaction_type")); });
        return out;
    }
}
