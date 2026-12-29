package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.core.ActionType;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The write side of the feed: every engagement the rest of the app already performs calls one
 * method here, and this class turns it into (a) a {@code social_activity} row when the action is
 * one that may become social context (spec §3.3), and (b) learned topic interest (spec §9).
 *
 * <p>Everything is asynchronous and best-effort on the bounded shared executor — a failure here
 * can never fail the user's like or comment, and the request path stays inside the 150 ms
 * interaction-write budget (§22.5). Writes are idempotent (the unique key on
 * {@code social_activity}), so a retried request records exactly one action (acceptance #25).</p>
 *
 * <p>Saves, views, hides and reports feed topic learning only — they are never written to
 * {@code social_activity}, so they cannot be shown to anyone (rule 3).</p>
 */
@Slf4j
@Component
public class FeedSignals {

    private static final int RECENT_ACTIVITY_CAP = 200;
    private static final int MAX_SOCIAL_ACTIONS_PER_HOUR = 300;
    private static final Duration RECENT_ACTIVITY_TTL = Duration.ofDays(7);

    private final SocialActivityStore store;
    private final TopicScoreStore topics;
    private final PostByIdRepository posts;
    private final SensitiveTopics sensitive;
    private final StringRedisTemplate redis;
    private final NamedParameterJdbcTemplate jdbc;
    private final ThreadPoolTaskExecutor taskExecutor;

    public FeedSignals(SocialActivityStore store, TopicScoreStore topics, PostByIdRepository posts,
                       SensitiveTopics sensitive, StringRedisTemplate redis, NamedParameterJdbcTemplate jdbc,
                       ThreadPoolTaskExecutor taskExecutor) {
        this.store = store; this.topics = topics; this.posts = posts; this.sensitive = sensitive;
        this.redis = redis; this.jdbc = jdbc; this.taskExecutor = taskExecutor;
    }

    // ── post engagement (Cassandra posts) ────────────────────────────────────

    public void liked(UUID actor, UUID postId) {
        async("like", () -> record(actor, postId, ActionType.LIKE, null, false, 1.0, 0.8));
    }

    /** A typed reaction from the picker (LOVE / INSIGHT / SUPPORT): shown as "reacted", not "liked". */
    public void reacted(UUID actor, UUID postId, String reactionType) {
        async("react", () -> {
            record(actor, postId, ActionType.REACTION, null, false, 1.2, 1.0);
            // the typed reaction supersedes the plain like in social context
            store.revoke(actor, postId, ActionType.LIKE, null);
        });
    }

    public void unliked(UUID actor, UUID postId) {
        async("unlike", () -> {
            store.revoke(actor, postId, ActionType.LIKE, null);
            store.revoke(actor, postId, ActionType.REACTION, null);
        });
    }

    public void commented(UUID actor, UUID postId, UUID commentId, boolean isReply) {
        async("comment", () -> record(actor, postId, isReply ? ActionType.REPLY : ActionType.COMMENT, commentId,
                false, isReply ? 1.5 : 2.0, 1.5));
    }

    public void commentRemoved(UUID commentId) {
        async("comment-removed", () -> store.revokeComment(commentId));
    }

    public void shared(UUID actor, UUID postId, boolean hasCaption) {
        async("share", () -> record(actor, postId, ActionType.SHARE, null, hasCaption, 2.5, 2.0));
    }

    /** Saves are private: they teach the feed, they are never shown (rule 3). */
    public void saved(UUID user, UUID postId) {
        async("save", () -> learn(user, postId, 2.5, 1.5));
    }

    /** A substantive read / full watch — interest without any social trace. */
    public void engagedDeeply(UUID user, UUID postId) {
        async("deep-engage", () -> learn(user, postId, 0.8, 0.8));
    }

    public void postRemoved(UUID postId) {
        async("post-removed", () -> store.revokePost(postId));
    }

    // ── other entities (research papers, questions) ──────────────────────────

    /** Generic entry for posts that live outside Cassandra (research, Q&A): the caller already knows the author. */
    public void onEntity(UUID actor, UUID entityId, UUID authorId, String entityType, ActionType action,
                         UUID commentId, boolean hasCaption, Integer topicId) {
        async("entity-" + action, () -> {
            if (actor == null || entityId == null || actor.equals(authorId)) return;
            if (!withinHumanRate(actor)) return;
            Integer topic = topicId != null ? topicId : topicOf(entityType, entityId);
            store.record(new ActivityRow(null, actor, entityId, authorId, entityType, action, null, commentId, hasCaption,
                    "PUBLIC", topic, null, sensitive.isSensitive(topic), Instant.now()));
            touchRecent(actor, entityId);
            if (topic != null) topics.bump(actor, topic, 1.5, 1.0);
        });
    }

    public void entityActionRevoked(UUID actor, UUID entityId, ActionType action, UUID commentId) {
        async("entity-revoke", () -> store.revoke(actor, entityId, action, commentId));
    }

    // ── internals ────────────────────────────────────────────────────────────

    private void record(UUID actor, UUID postId, ActionType action, UUID commentId, boolean hasCaption,
                        double longW, double shortW) {
        if (actor == null || postId == null) return;
        if (!withinHumanRate(actor)) return;
        PostByIdEntity p = posts.findById(postId).orElse(null);
        if (p == null) return;
        // Learning happens even for one's own post? No: liking your own post is not interest.
        boolean own = actor.equals(p.getAuthorId());
        if (!own && p.getTopicId() != null) topics.bump(actor, p.getTopicId(), longW, shortW);
        if (own) return;                                         // self-actions never become social context
        String vis = p.getVisibility() == null ? "PUBLIC" : p.getVisibility().toUpperCase();
        if ("ONLY_ME".equals(vis) || "PRIVATE".equals(vis)) return;   // nobody else can see it, so nobody can be told about it
        store.record(new ActivityRow(null, actor, postId, p.getAuthorId(), "POST", action, null, commentId, hasCaption,
                vis, p.getTopicId(), null, sensitive.isSensitive(p.getTopicId()), Instant.now()));
        touchRecent(actor, postId);
    }

    /**
     * Anti-abuse (§10): an account performing more social actions per hour than a person plausibly can (like farming,
     * automation, engagement exchanges) stops producing social context. Their actions still count on the post — only the
     * amplification to other people is withheld. Fails open: without Redis nothing is dropped.
     */
    private boolean withinHumanRate(UUID actor) {
        try {
            String key = "social:rate:" + actor + ":" + (System.currentTimeMillis() / 3_600_000L);
            Long n = redis.opsForValue().increment(key);
            if (n != null && n == 1L) redis.expire(key, Duration.ofHours(2));
            return n == null || n <= MAX_SOCIAL_ACTIONS_PER_HOUR;
        } catch (Exception e) { return true; }
    }

    /** "Searches for a new topic → temporarily increase its relevance" (§9): short-term interest only. */
    public void searched(UUID user, String query) {
        if (user == null || query == null || query.isBlank() || query.length() > 80) return;
        async("search", () -> {
            String q = query.trim().toLowerCase();
            List<Integer> ids = jdbc.queryForList("""
                    SELECT id FROM topics WHERE status = 'APPROVED' AND archived_at IS NULL
                       AND (lower(name_en) = :q OR name_ar = :q OR name_ckb = :q OR slug = :q) LIMIT 3
                    """, new MapSqlParameterSource("q", q), Integer.class);
            for (Integer id : ids) topics.bump(user, id, 0.0, 2.0);
        });
    }

    /** First topic a paper or question is filed under; null when it has none. */
    private Integer topicOf(String entityType, UUID entityId) {
        String sql = "RESEARCH".equals(entityType)
                ? "SELECT topic_id FROM research_topics WHERE research_id = :id ORDER BY topic_id LIMIT 1"
                : "QUESTION".equals(entityType)
                ? "SELECT topic_id FROM question_topics WHERE question_id = :id ORDER BY topic_id LIMIT 1" : null;
        if (sql == null) return null;
        try {
            var l = jdbc.queryForList(sql, new MapSqlParameterSource("id", entityId), Integer.class);
            return l.isEmpty() ? null : l.get(0);
        } catch (Exception e) { return null; }
    }

    private void learn(UUID user, UUID postId, double longW, double shortW) {
        if (user == null || postId == null) return;
        posts.findById(postId).ifPresent(p -> {
            if (p.getTopicId() != null && !user.equals(p.getAuthorId())) topics.bump(user, p.getTopicId(), longW, shortW);
        });
    }

    /** {@code actor:{id}:recent_activity} — a cheap per-actor list the social retriever can read (§22.3). */
    private void touchRecent(UUID actor, UUID postId) {
        try {
            String key = "actor:" + actor + ":recent_activity";
            redis.opsForZSet().add(key, postId.toString(), Instant.now().toEpochMilli());
            Long size = redis.opsForZSet().zCard(key);
            if (size != null && size > RECENT_ACTIVITY_CAP) redis.opsForZSet().removeRange(key, 0, size - RECENT_ACTIVITY_CAP - 1);
            redis.expire(key, RECENT_ACTIVITY_TTL);
        } catch (Exception e) { log.debug("[SIGNALS] recent-activity cache skipped: {}", e.getMessage()); }
    }

    private void async(String what, Runnable r) {
        try {
            taskExecutor.execute(() -> {
                try { r.run(); } catch (Exception e) { log.debug("[SIGNALS] {} skipped: {}", what, e.getMessage()); }
            });
        } catch (Exception e) {
            log.debug("[SIGNALS] executor rejected {}: {}", what, e.getMessage());
        }
    }
}
