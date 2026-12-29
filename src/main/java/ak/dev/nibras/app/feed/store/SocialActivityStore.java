package ak.dev.nibras.app.feed.store;

import ak.dev.nibras.app.feed.core.ActionType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * {@code social_activity}: the engagement actions that may become social context (spec §23).
 * Rows are revoked, never deleted, so the delivery-time re-check sees a retraction
 * (spec §3.4 "retroactive effect"). The unique key makes every write idempotent.
 */
@Component
public class SocialActivityStore {

    private final NamedParameterJdbcTemplate jdbc;

    public SocialActivityStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record ActivityRow(UUID id, UUID actorId, UUID postId, UUID postAuthorId, String entityType,
                              ActionType action, String reactionType, UUID commentId, boolean hasCaption,
                              String visibilityScope, Integer topicId, String topicClass, boolean suppressed,
                              Instant createdAt) { }

    /** Insert, or revive a revoked row (a re-like is a fresh like). */
    public void record(ActivityRow r) {
        var p = new MapSqlParameterSource()
                .addValue("id", r.id() == null ? UUID.randomUUID() : r.id())
                .addValue("actor", r.actorId()).addValue("post", r.postId())
                .addValue("author", r.postAuthorId()).addValue("entity", r.entityType() == null ? "POST" : r.entityType())
                .addValue("action", r.action().name()).addValue("reaction", r.reactionType())
                .addValue("comment", r.commentId()).addValue("cap", r.hasCaption())
                .addValue("scope", r.visibilityScope() == null ? "PUBLIC" : r.visibilityScope())
                .addValue("topic", r.topicId()).addValue("tclass", r.topicClass()).addValue("supp", r.suppressed())
                .addValue("at", Db.ts(r.createdAt() == null ? Instant.now() : r.createdAt()))
                .addValue("zero", Db.ZERO);
        int revived = jdbc.update("""
                UPDATE social_activity
                   SET revoked_at = NULL, created_at = :at, has_caption = :cap, reaction_type = :reaction,
                       visibility_scope = :scope, topic_id = :topic, topic_class = :tclass, is_suppressed = :supp,
                       post_author_id = :author
                 WHERE actor_id = :actor AND post_id = :post AND action_type = :action
                   AND COALESCE(comment_id, :zero) = COALESCE(CAST(:comment AS uuid), :zero)
                """, p);
        if (revived == 0) {
            jdbc.update("""
                    INSERT INTO social_activity (id, actor_id, post_id, post_author_id, entity_type, action_type,
                        reaction_type, comment_id, has_caption, visibility_scope, topic_id, topic_class,
                        is_suppressed, created_at)
                    VALUES (:id, :actor, :post, :author, :entity, :action, :reaction, CAST(:comment AS uuid), :cap,
                        :scope, :topic, :tclass, :supp, :at)
                    ON CONFLICT DO NOTHING
                    """, p);
        }
    }

    public int revoke(UUID actorId, UUID postId, ActionType action, UUID commentId) {
        return jdbc.update("""
                UPDATE social_activity SET revoked_at = :now
                 WHERE actor_id = :actor AND post_id = :post AND action_type = :action AND revoked_at IS NULL
                   AND COALESCE(comment_id, :zero) = COALESCE(CAST(:comment AS uuid), :zero)
                """, new MapSqlParameterSource().addValue("now", Db.ts(Instant.now())).addValue("actor", actorId)
                .addValue("post", postId).addValue("action", action.name()).addValue("comment", commentId)
                .addValue("zero", Db.ZERO));
    }

    /** A deleted/hidden comment removes every action that pointed at it. */
    public int revokeComment(UUID commentId) {
        return jdbc.update("UPDATE social_activity SET revoked_at = :now WHERE comment_id = :c AND revoked_at IS NULL",
                new MapSqlParameterSource("now", Db.ts(Instant.now())).addValue("c", commentId));
    }

    /** A deleted / removed / moderated post carries no social context at all. */
    public int revokePost(UUID postId) {
        return jdbc.update("UPDATE social_activity SET revoked_at = :now WHERE post_id = :p AND revoked_at IS NULL",
                new MapSqlParameterSource("now", Db.ts(Instant.now())).addValue("p", postId));
    }

    /** Live (non-revoked, non-suppressed) actions on these posts since {@code since}. */
    public List<ActivityRow> forPosts(Collection<UUID> postIds, Instant since) {
        if (postIds == null || postIds.isEmpty()) return List.of();
        return jdbc.query("""
                SELECT * FROM social_activity
                 WHERE post_id = ANY(:posts) AND revoked_at IS NULL AND is_suppressed = false
                   AND created_at >= :since
                 ORDER BY created_at DESC
                """, new MapSqlParameterSource("posts", uuids(postIds)).addValue("since", Db.ts(since)),
                (rs, i) -> map(rs));
    }

    /**
     * Candidate retrieval (spec §8): the newest live actions of the viewer's top actors,
     * strictly older than {@code before} so the keyset cursor stays loss-free.
     */
    public List<ActivityRow> recentByActors(Collection<UUID> actorIds, Instant since, Instant before, int limit) {
        if (actorIds == null || actorIds.isEmpty()) return List.of();
        return jdbc.query("""
                SELECT * FROM social_activity
                 WHERE actor_id = ANY(:actors) AND revoked_at IS NULL AND is_suppressed = false
                   AND created_at >= :since AND created_at < :before
                 ORDER BY created_at DESC LIMIT :lim
                """, new MapSqlParameterSource("actors", uuids(actorIds)).addValue("since", Db.ts(since))
                .addValue("before", Db.ts(before == null ? Instant.now().plusSeconds(60) : before)).addValue("lim", limit),
                (rs, i) -> map(rs));
    }

    /** Decayed interaction mass between a viewer and each of {@code others}, both directions (§3.2). */
    public Map<UUID, double[]> decayedInteractions(UUID viewer, Collection<UUID> others, Instant now, double halfLifeDays) {
        if (others == null || others.isEmpty()) return Map.of();
        Map<UUID, double[]> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT CASE WHEN actor_id = :v THEN post_author_id ELSE actor_id END AS other,
                       SUM(CASE WHEN actor_id = :v THEN POWER(0.5, GREATEST(0, EXTRACT(EPOCH FROM (:now - created_at))) / 86400.0 / :hl) ELSE 0 END) AS out_i,
                       SUM(CASE WHEN actor_id <> :v THEN POWER(0.5, GREATEST(0, EXTRACT(EPOCH FROM (:now - created_at))) / 86400.0 / :hl) ELSE 0 END) AS in_i
                  FROM social_activity
                 WHERE revoked_at IS NULL
                   AND ((actor_id = :v AND post_author_id = ANY(:others)) OR (post_author_id = :v AND actor_id = ANY(:others)))
                 GROUP BY 1
                """, new MapSqlParameterSource("v", viewer).addValue("others", uuids(others))
                .addValue("now", Db.ts(now)).addValue("hl", halfLifeDays),
                rs -> { out.put(Db.uuid(rs, "other"), new double[]{rs.getDouble("out_i"), rs.getDouble("in_i")}); });
        return out;
    }

    /** Unique valid engagers per post in the window — the trending numerator (§18). */
    public List<Map.Entry<UUID, Integer>> engagersSince(Instant since, int minEngagers, int limit) {
        List<Map.Entry<UUID, Integer>> out = new java.util.ArrayList<>();
        jdbc.query("""
                SELECT post_id, COUNT(DISTINCT actor_id) AS n
                  FROM social_activity
                 WHERE revoked_at IS NULL AND created_at >= :since AND visibility_scope = 'PUBLIC'
                 GROUP BY post_id HAVING COUNT(DISTINCT actor_id) >= :min
                 ORDER BY n DESC LIMIT :lim
                """, new MapSqlParameterSource("since", Db.ts(since)).addValue("min", minEngagers).addValue("lim", limit),
                rs -> { out.add(Map.entry(Db.uuid(rs, "post_id"), rs.getInt("n"))); });
        return out;
    }

    /** Distinct people (any relationship) who reacted — feeds the reactors endpoint. */
    public List<ActivityRow> reactorsOf(UUID postId, int limit) {
        return jdbc.query("""
                SELECT * FROM social_activity WHERE post_id = :p AND revoked_at IS NULL
                   AND action_type IN ('LIKE','REACTION') ORDER BY created_at DESC LIMIT :lim
                """, new MapSqlParameterSource("p", postId).addValue("lim", limit), (rs, i) -> map(rs));
    }

    private static ActivityRow map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ActivityRow(Db.uuid(rs, "id"), Db.uuid(rs, "actor_id"), Db.uuid(rs, "post_id"),
                Db.uuid(rs, "post_author_id"), rs.getString("entity_type"),
                ActionType.parse(rs.getString("action_type")), rs.getString("reaction_type"),
                Db.uuid(rs, "comment_id"), rs.getBoolean("has_caption"), rs.getString("visibility_scope"),
                Db.integer(rs, "topic_id"), rs.getString("topic_class"), rs.getBoolean("is_suppressed"),
                Db.inst(rs, "created_at"));
    }
}
