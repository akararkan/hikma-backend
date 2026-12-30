package ak.dev.nibras.app.settings.data.erasure;

import ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle;
import ak.dev.nibras.app.media.service.MediaDeleteService;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.search.api.QueryLogService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Instant;
import java.util.*;

/**
 * The erasure steps of the subsystems built for feed v2, media pipelines, moderation workflow, chat media and search
 * (docs/privacy/ACCOUNT_ERASURE.md has the table of what each step removes, anonymizes or deliberately keeps). The older
 * stores (activity ledger, reel views, contact hashes, suggestions, log trails, export archives) are still purged by
 * {@code AccountLifecycleService.anonymizeAndPurge}, unchanged.
 *
 * <p>Every statement is idempotent (DELETE / UPDATE by user), so a retried or repeated step is harmless. A table that does
 * not exist (a subsystem switched off, a schema not yet migrated) is skipped, not failed.</p>
 */
@Slf4j
@Configuration
public class ErasureSteps {

    /** Simple step from a lambda. */
    record SimpleStep(String name, AccountErasure.Phase phase, StepBody body) implements AccountErasure.Step {
        @Override public void run(UUID userId) throws Exception { body.run(userId); }
    }

    @FunctionalInterface
    interface StepBody { void run(UUID userId) throws Exception; }

    // ── DEACTIVATE ──────────────────────────────────────────────────────────

    /** Out of people search at once; their posts leave the search index (the gate already hides them; this removes them). */
    @Bean
    AccountErasure.Step searchDeindexStep(NamedParameterJdbcTemplate jdbc) {
        return new SimpleStep("search.deindex", AccountErasure.Phase.DEACTIVATE, u -> {
            Sql sql = new Sql(jdbc, u);
            sql.run("search_people", "UPDATE search_people SET searchable = false WHERE user_id = :u");
            sql.run("search_documents", "DELETE FROM search_documents WHERE author_id = :u");
        });
    }

    /** Live location shares end now (reason REVOKED) — before any grace period, never after it. */
    @Bean
    AccountErasure.Step chatLiveStep(@Lazy ChatMediaLifecycle chat) {
        return new SimpleStep("chat.live-location", AccountErasure.Phase.DEACTIVATE, chat::onAccountDisabled);
    }

    // ── ERASE ───────────────────────────────────────────────────────────────

    /**
     * Search: history, settings, tag follows, people row, the raw query log rows still linkable to the user (and their
     * feedback), plus everything keyed by the user's posts — documents, tag assignments (so tag counts drop them), feedback
     * about them and judged-set rows that used them (the judged set must be rebuilt from synthetic examples; see the doc).
     */
    @Bean
    AccountErasure.Step searchEraseStep(NamedParameterJdbcTemplate jdbc, QueryLogService logs, PostByAuthorRepository posts,
                                        org.springframework.beans.factory.ObjectProvider<ak.dev.nibras.app.post.actions.PostPurgeQueue> deletedPosts) {
        return new SimpleStep("search.erase", AccountErasure.Phase.ERASE, u -> {
            logs.eraseUser(u);
            Sql sql = new Sql(jdbc, u);
            sql.run("search_documents", "DELETE FROM search_documents WHERE author_id = :u");
            List<UUID> ids = postIdsOf(posts, u);
            // soft-deleted posts are no longer in the profile feed: their ids come from the purge queue
            var queue = deletedPosts == null ? null : deletedPosts.getIfAvailable();
            if (queue != null) for (UUID id : queue.pendingPostsOf(u)) if (!ids.contains(id)) ids.add(id);
            for (int i = 0; i < ids.size(); i += 500) {
                List<UUID> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
                sql.run("content_tags", "DELETE FROM content_tags WHERE content_id IN (:ids)", chunk);
                sql.run("search_feedback", "DELETE FROM search_feedback WHERE content_id IN (:ids)", chunk);
                sql.run("search_judgments", "DELETE FROM search_judgments WHERE content_id IN (:ids)", chunk);
                sql.run("search_enrichment", "DELETE FROM search_enrichment WHERE content_id IN (:ids)", chunk);
            }
        });
    }

    /** Feed v2 signals about and by the user (relationship scores, friend activity, impressions, feedback, visits …). */
    @Bean
    AccountErasure.Step feedEraseStep(NamedParameterJdbcTemplate jdbc) {
        return new SimpleStep("feed.signals", AccountErasure.Phase.ERASE, u -> {
            Sql sql = new Sql(jdbc, u);
            sql.run("social_activity", "DELETE FROM social_activity WHERE actor_id = :u OR post_author_id = :u");
            sql.run("feed_impressions", "DELETE FROM feed_impressions WHERE user_id = :u");
            sql.run("feed_feedback", "DELETE FROM feed_feedback WHERE user_id = :u OR author_id = :u");
            sql.run("feed_muted_actors", "DELETE FROM feed_muted_actors WHERE viewer_id = :u OR actor_id = :u");
            sql.run("feed_story_log", "DELETE FROM feed_story_log WHERE user_id = :u");
            sql.run("user_relationship_scores", "DELETE FROM user_relationship_scores WHERE viewer_id = :u OR actor_id = :u");
            sql.run("user_privacy_settings", "DELETE FROM user_privacy_settings WHERE user_id = :u");
            sql.run("user_topic_scores", "DELETE FROM user_topic_scores WHERE user_id = :u");
            sql.run("profile_visits", "DELETE FROM profile_visits WHERE viewer_id = :u OR target_id = :u");
            sql.run("post_reaction_types", "DELETE FROM post_reaction_types WHERE user_id = :u");
            sql.run("reel_views", "DELETE FROM reel_views WHERE user_id = :u");
        });
    }

    /**
     * Media: every asset the user owns is deleted now (originals, renditions, optimized image variants, video renditions,
     * quarantined copies — MediaDeleteService is idempotent and the image / video rows cascade from the asset), then the
     * user's upload sessions. Done in batches; a retry resumes with whatever is left.
     */
    @Bean
    AccountErasure.Step mediaEraseStep(NamedParameterJdbcTemplate jdbc, @Lazy MediaDeleteService deletes) {
        return new SimpleStep("media.assets", AccountErasure.Phase.ERASE, u -> {
            Sql sql = new Sql(jdbc, u);
            for (int round = 0; round < 200; round++) {
                List<UUID> ids = sql.ids("media_assets", "SELECT id FROM media_assets WHERE owner_id = :u LIMIT 200");
                if (ids.isEmpty()) break;
                for (UUID id : ids) deletes.deleteAssetNow(id);
            }
            if (!sql.ids("media_assets", "SELECT id FROM media_assets WHERE owner_id = :u LIMIT 1").isEmpty()) {
                throw new IllegalStateException("media assets remain after the delete rounds; will retry");
            }
            sql.run("upload_sessions", "DELETE FROM upload_sessions WHERE owner_id = :u");
        });
    }

    /**
     * Moderation workflow: decisions, scores and the audit trail are KEPT as moderation evidence (same policy as reports and
     * strikes: ids resolve to the account tombstone). {@code moderation_actions} is append-only by trigger and holds no words
     * of the user (the owner's rows carry the label "owner", the action and a length), so it is left untouched; what the
     * user WROTE — the appeal text on {@code media_moderation} — is removed.
     */
    @Bean
    AccountErasure.Step moderationEraseStep(NamedParameterJdbcTemplate jdbc) {
        return new SimpleStep("moderation.anonymize", AccountErasure.Phase.ERASE, u -> {
            Sql sql = new Sql(jdbc, u);
            sql.run("media_moderation", "UPDATE media_moderation SET appeal_text = NULL WHERE owner_id = :u AND appeal_text IS NOT NULL");
        });
    }

    /** Chat media: files and voice messages the user sent are removed, live shares end, chat media preferences go. */
    @Bean
    AccountErasure.Step chatEraseStep(NamedParameterJdbcTemplate jdbc, @Lazy ChatMediaLifecycle chat) {
        return new SimpleStep("chat.media", AccountErasure.Phase.ERASE, u -> {
            chat.onAccountDeleted(u);
            new Sql(jdbc, u).run("chat_user_preferences", "DELETE FROM chat_user_preferences WHERE user_id = :u");
        });
    }

    /** Your activity, manage tabs: the author's "my comments" and "comments I liked" index partitions (docs/activity-manage/). */
    @Bean
    AccountErasure.Step activityManageEraseStep(ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository comments,
                                                ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository commentLikes) {
        return new SimpleStep("activity.manage", AccountErasure.Phase.ERASE, u -> {
            comments.deletePartition(u);
            commentLikes.deletePartition(u);
        });
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    static List<UUID> postIdsOf(PostByAuthorRepository posts, UUID author) {
        List<UUID> out = new ArrayList<>();
        List<PostByAuthorEntity> page = posts.firstPage(author, 500);
        for (int guard = 0; guard < 2_000 && page != null && !page.isEmpty(); guard++) {
            for (PostByAuthorEntity p : page) if (p.getPostId() != null) out.add(p.getPostId());
            Instant last = page.get(page.size() - 1).getCreatedAt();
            if (page.size() < 500 || last == null) break;
            page = posts.nextPage(author, last, 500);
        }
        return out;
    }

    /** Runs a statement only when its table exists; a missing table is a skipped store, not an error. */
    static final class Sql {
        private final NamedParameterJdbcTemplate jdbc;
        private final UUID user;
        private final Map<String, Boolean> exists = new HashMap<>();

        Sql(NamedParameterJdbcTemplate jdbc, UUID user) { this.jdbc = jdbc; this.user = user; }

        boolean has(String table) {
            return exists.computeIfAbsent(table, t -> Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT to_regclass(:t) IS NOT NULL", Map.of("t", "public." + t), Boolean.class)));
        }

        int run(String table, String statement) {
            if (!has(table)) return 0;
            return jdbc.update(statement, new MapSqlParameterSource("u", user));
        }

        int run(String table, String statement, List<UUID> ids) {
            if (!has(table) || ids.isEmpty()) return 0;
            return jdbc.update(statement, new MapSqlParameterSource("u", user).addValue("ids", ids));
        }

        List<UUID> ids(String table, String query) {
            if (!has(table)) return List.of();
            return jdbc.queryForList(query, new MapSqlParameterSource("u", user), UUID.class);
        }
    }
}
