package ak.dev.nibras.app.feed.store;

import ak.dev.nibras.app.feed.core.SocialModels.ActivitySettings;
import ak.dev.nibras.app.feed.core.SocialModels.ShareWith;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static ak.dev.nibras.app.common.jdbc.Sql.uuids;

/**
 * Viewer / actor preferences of the feed: activity-sharing settings ({@code user_privacy_settings}),
 * muted friend activity ({@code feed_muted_actors}) and the explicit negative feedback log
 * ({@code feed_feedback}).
 */
@Component
public class FeedPreferenceStore {

    private final NamedParameterJdbcTemplate jdbc;

    public FeedPreferenceStore(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    // ── activity sharing (actor side) ────────────────────────────────────────

    public ActivitySettings settingsOf(UUID userId) {
        return bulkSettings(List.of(userId)).getOrDefault(userId, ActivitySettings.DEFAULT);
    }

    /** Users without a row use the default (FOLLOWERS) — they never opted out and never opted wider. */
    public Map<UUID, ActivitySettings> bulkSettings(Collection<UUID> userIds) {
        if (userIds == null || userIds.isEmpty()) return Map.of();
        Map<UUID, ActivitySettings> out = new HashMap<>();
        jdbc.query("SELECT * FROM user_privacy_settings WHERE user_id = ANY(:ids)",
                new MapSqlParameterSource("ids", uuids(userIds)),
                rs -> { out.put(Db.uuid(rs, "user_id"), new ActivitySettings(
                        ShareWith.parse(rs.getString("share_activity_with")),
                        rs.getBoolean("share_likes"), rs.getBoolean("share_comments"), rs.getBoolean("share_shares"))); });
        return out;
    }

    public void saveSettings(UUID userId, ActivitySettings s) {
        jdbc.update("""
                INSERT INTO user_privacy_settings (user_id, share_activity_with, share_likes, share_comments, share_shares, updated_at)
                VALUES (:u, :w, :l, :c, :s, :now)
                ON CONFLICT (user_id) DO UPDATE SET share_activity_with = :w, share_likes = :l,
                    share_comments = :c, share_shares = :s, updated_at = :now
                """, new MapSqlParameterSource("u", userId).addValue("w", s.shareWith().name())
                .addValue("l", s.shareLikes()).addValue("c", s.shareComments()).addValue("s", s.shareShares())
                .addValue("now", Db.ts(Instant.now())));
    }

    // ── mute friend activity (viewer side) ───────────────────────────────────

    public Set<UUID> mutedActors(UUID viewer) {
        return new HashSet<>(jdbc.queryForList("SELECT actor_id FROM feed_muted_actors WHERE viewer_id = :v",
                new MapSqlParameterSource("v", viewer), UUID.class));
    }

    public void muteActor(UUID viewer, UUID actor) {
        jdbc.update("INSERT INTO feed_muted_actors (viewer_id, actor_id, created_at) VALUES (:v, :a, :now) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource("v", viewer).addValue("a", actor).addValue("now", Db.ts(Instant.now())));
    }

    public void unmuteActor(UUID viewer, UUID actor) {
        jdbc.update("DELETE FROM feed_muted_actors WHERE viewer_id = :v AND actor_id = :a",
                new MapSqlParameterSource("v", viewer).addValue("a", actor));
    }

    // ── explicit feedback ────────────────────────────────────────────────────

    public record Feedback(UUID id, UUID userId, UUID postId, UUID authorId, Integer topicId,
                           String kind, String scope, String reason, String surface, Instant createdAt) { }

    public UUID addFeedback(Feedback f) {
        UUID id = f.id() == null ? UUID.randomUUID() : f.id();
        jdbc.update("""
                INSERT INTO feed_feedback (id, user_id, post_id, author_id, topic_id, kind, scope, reason, surface, created_at)
                VALUES (:id, :u, :p, :a, :t, :k, :s, :r, :surf, :at)
                """, new MapSqlParameterSource("id", id).addValue("u", f.userId()).addValue("p", f.postId())
                .addValue("a", f.authorId()).addValue("t", f.topicId()).addValue("k", f.kind()).addValue("s", f.scope())
                .addValue("r", f.reason()).addValue("surf", f.surface())
                .addValue("at", Db.ts(f.createdAt() == null ? Instant.now() : f.createdAt())));
        return id;
    }

    /** Marks a feedback row as being about a research paper or a question (analytics; the id itself is type-agnostic). */
    public void setContentType(UUID feedbackId, String contentType) {
        try {
            jdbc.update("UPDATE feed_feedback SET content_type = :t WHERE id = :id", new MapSqlParameterSource("id", feedbackId).addValue("t", contentType));
        } catch (RuntimeException e) {
            // column added by migration 021; before it is applied the feedback itself is stored fine without the type
        }
    }

    /** Undo a feedback row (the card's "Undo"). Only the owner may undo. */
    public boolean undoFeedback(UUID userId, UUID feedbackId) {
        return jdbc.update("UPDATE feed_feedback SET undone_at = :now WHERE id = :id AND user_id = :u AND undone_at IS NULL",
                new MapSqlParameterSource("now", Db.ts(Instant.now())).addValue("id", feedbackId).addValue("u", userId)) > 0;
    }

    /** Active feedback of the last {@code days} days — the hard + soft negative filters. */
    public List<Feedback> activeFeedback(UUID userId, int days) {
        return jdbc.query("""
                SELECT * FROM feed_feedback WHERE user_id = :u AND undone_at IS NULL AND created_at >= :since
                 ORDER BY created_at DESC LIMIT 2000
                """, new MapSqlParameterSource("u", userId)
                .addValue("since", Db.ts(Instant.now().minusSeconds(days * 86400L))),
                (rs, i) -> new Feedback(Db.uuid(rs, "id"), Db.uuid(rs, "user_id"), Db.uuid(rs, "post_id"),
                        Db.uuid(rs, "author_id"), Db.integer(rs, "topic_id"), rs.getString("kind"),
                        rs.getString("scope"), rs.getString("reason"), rs.getString("surface"), Db.inst(rs, "created_at")));
    }
}
