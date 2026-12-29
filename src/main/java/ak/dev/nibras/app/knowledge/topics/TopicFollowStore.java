package ak.dev.nibras.app.knowledge.topics;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Who follows which topic ({@code topic_follows}). The (user, topic) primary
 * key makes a double follow impossible; {@code topics.follower_count} moves in
 * the same transaction and only when a row was really added or removed, so it
 * cannot drift under concurrent clicks.
 */
@Component
public class TopicFollowStore {

    private final NamedParameterJdbcTemplate jdbc;

    public TopicFollowStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return {@code true} if the follow is new */
    @Transactional
    public boolean follow(UUID userId, Integer topicId) {
        var p = params(userId, topicId);
        int added = jdbc.update("INSERT INTO topic_follows (user_id, topic_id) VALUES (:user, :topic) "
                + "ON CONFLICT DO NOTHING", p);
        if (added > 0) {
            jdbc.update("UPDATE topics SET follower_count = follower_count + 1 WHERE id = :topic", p);
        }
        return added > 0;
    }

    /** @return {@code true} if a follow was removed */
    @Transactional
    public boolean unfollow(UUID userId, Integer topicId) {
        var p = params(userId, topicId);
        int removed = jdbc.update("DELETE FROM topic_follows WHERE user_id = :user AND topic_id = :topic", p);
        if (removed > 0) {
            jdbc.update("UPDATE topics SET follower_count = GREATEST(follower_count - 1, 0) WHERE id = :topic", p);
        }
        return removed > 0;
    }

    /** Topic ids the user follows, most recent first. */
    public List<Integer> followedBy(UUID userId) {
        if (userId == null) return List.of();
        return jdbc.queryForList("SELECT topic_id FROM topic_follows WHERE user_id = :user ORDER BY created_at DESC",
                new MapSqlParameterSource("user", userId), Integer.class);
    }

    public Set<Integer> followedSet(UUID userId) {
        return new HashSet<>(followedBy(userId));
    }

    public long followerCount(Integer topicId) {
        Long n = jdbc.queryForObject("SELECT follower_count FROM topics WHERE id = :topic",
                new MapSqlParameterSource("topic", topicId), Long.class);
        return n == null ? 0 : n;
    }

    private static MapSqlParameterSource params(UUID userId, Integer topicId) {
        return new MapSqlParameterSource("user", userId).addValue("topic", topicId);
    }
}
