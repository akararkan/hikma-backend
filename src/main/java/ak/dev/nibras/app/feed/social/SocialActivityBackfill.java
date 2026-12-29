package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.core.ActionType;
import ak.dev.nibras.app.feed.store.SocialActivityStore;
import ak.dev.nibras.app.feed.store.SocialActivityStore.ActivityRow;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * One-off (and re-runnable) import of engagement that existed BEFORE the feed hooks were in place: likes, approved
 * comments and shares on recent public posts become {@code social_activity} rows, and likes teach the topic profile.
 * Without it the friend-activity stories and Trending start empty and only fill as people act from now on.
 *
 * <p>Idempotent (the unique key swallows repeats), bounded ({@code limit} posts, activity inside the social window
 * only) and privacy-preserving: it only reads rows the app already treats as public engagement; saves and views are
 * never imported (rule 3). Retained actions still pass the full privacy filter at read time.</p>
 */
@Slf4j
@Service
public class SocialActivityBackfill {

    public record Result(int postsScanned, int likes, int comments, int shares, int skipped) { }

    private final CqlOperations cql;
    private final SocialActivityStore store;
    private final TopicScoreStore topics;
    private final SensitiveTopics sensitive;

    public SocialActivityBackfill(CqlOperations cql, SocialActivityStore store, TopicScoreStore topics, SensitiveTopics sensitive) {
        this.cql = cql; this.store = store; this.topics = topics; this.sensitive = sensitive;
    }

    public Result run(int days, int limit) {
        Instant since = Instant.now().minus(Math.max(1, Math.min(days, 30)), ChronoUnit.DAYS);
        int scanned = 0, likes = 0, comments = 0, shares = 0, skipped = 0;
        List<PostRow> posts = cql.query(
                "SELECT id, author_id, status, visibility, topic_id, created_at FROM posts_by_id LIMIT ?",
                (rs, i) -> new PostRow(rs.getUuid("id"), rs.getUuid("author_id"), rs.getString("status"),
                        rs.getString("visibility"), rs.isNull("topic_id") ? null : rs.getInt("topic_id"),
                        rs.getInstant("created_at")), Math.max(1, Math.min(limit, 20000)));
        for (PostRow p : posts) {
            scanned++;
            String vis = p.visibility() == null ? "PUBLIC" : p.visibility().toUpperCase();
            if (p.status() != null && !"PUBLISHED".equalsIgnoreCase(p.status())) { skipped++; continue; }
            if ("ONLY_ME".equals(vis) || "PRIVATE".equals(vis)) { skipped++; continue; }
            try {
                for (var r : cql.queryForList("SELECT user_id, created_at FROM reactions_by_post WHERE post_id = ?", p.id())) {
                    UUID actor = (UUID) r.get("user_id");
                    Instant at = (Instant) r.get("created_at");
                    if (actor == null || actor.equals(p.authorId()) || at == null || at.isBefore(since)) continue;
                    store.record(row(actor, p, ActionType.LIKE, null, false, at, vis));
                    if (p.topicId() != null) topics.bump(actor, p.topicId(), 1.0, 0.0);
                    likes++;
                }
                for (var r : cql.queryForList("SELECT comment_id, author_id, created_at, is_deleted, moderation_status FROM comments_by_post WHERE post_id = ?", p.id())) {
                    UUID actor = (UUID) r.get("author_id");
                    Instant at = (Instant) r.get("created_at");
                    String st = (String) r.get("moderation_status");
                    boolean approved = st == null || st.isBlank() || "APPROVED".equalsIgnoreCase(st);
                    if (actor == null || actor.equals(p.authorId()) || at == null || at.isBefore(since)
                            || Boolean.TRUE.equals(r.get("is_deleted")) || !approved) continue;
                    store.record(row(actor, p, ActionType.COMMENT, (UUID) r.get("comment_id"), false, at, vis));
                    comments++;
                }
                for (var r : cql.queryForList("SELECT sharer_id, caption, created_at FROM shares_by_post WHERE post_id = ?", p.id())) {
                    UUID actor = (UUID) r.get("sharer_id");
                    Instant at = (Instant) r.get("created_at");
                    if (actor == null || actor.equals(p.authorId()) || at == null || at.isBefore(since)) continue;
                    String caption = (String) r.get("caption");
                    store.record(row(actor, p, ActionType.SHARE, null, caption != null && !caption.isBlank(), at, vis));
                    shares++;
                }
            } catch (Exception e) {
                log.debug("[BACKFILL] post {} skipped: {}", p.id(), e.getMessage());
                skipped++;
            }
        }
        log.info("[BACKFILL] scanned={} likes={} comments={} shares={} skipped={}", scanned, likes, comments, shares, skipped);
        return new Result(scanned, likes, comments, shares, skipped);
    }

    private ActivityRow row(UUID actor, PostRow p, ActionType type, UUID commentId, boolean caption, Instant at, String vis) {
        return new ActivityRow(null, actor, p.id(), p.authorId(), "POST", type, null, commentId, caption, vis,
                p.topicId(), null, sensitive.isSensitive(p.topicId()), at);
    }

    private record PostRow(UUID id, UUID authorId, String status, String visibility, Integer topicId, Instant createdAt) { }
}
