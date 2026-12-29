package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.pagination.Keyset;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Reads and writes {@code posts_by_topic}: the posts of a topic, newest first,
 * paged by keyset {@code (created_at, post_id)}.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostTopicIndex {

    private final CqlOperations cql;

    /** One indexed post, enough to merge pages from several topics and hydrate them. */
    public record Entry(UUID postId, Instant createdAt) {
        public Keyset keyset() {
            return new Keyset(LocalDateTime.ofInstant(createdAt, ZoneOffset.UTC), postId);
        }
    }

    public void add(PostByIdEntity post) {
        if (post.getTopicId() == null || post.getCreatedAt() == null) return;
        cql.execute("INSERT INTO posts_by_topic (topic_id, created_at, post_id, author_id, post_type) VALUES (?, ?, ?, ?, ?)",
                post.getTopicId(), post.getCreatedAt(), post.getId(), post.getAuthorId(), post.getPostType());
    }

    public void remove(Integer topicId, Instant createdAt, UUID postId) {
        if (topicId == null || createdAt == null) return;
        try {
            cql.execute("DELETE FROM posts_by_topic WHERE topic_id = ? AND created_at = ? AND post_id = ?",
                    topicId, createdAt, postId);
        } catch (Exception e) {
            log.warn("[POST-TOPIC] index cleanup failed for {}: {}", postId, e.getMessage());
        }
    }

    /**
     * The newest {@code limit} posts after {@code after} across all {@code topicIds}
     * (one partition read per topic, merged), newest first.
     */
    public List<Entry> page(Collection<Integer> topicIds, Keyset after, int limit) {
        List<Entry> merged = new ArrayList<>();
        for (Integer topicId : topicIds) {
            List<Entry> rows = after == null
                    ? cql.query("SELECT post_id, created_at FROM posts_by_topic WHERE topic_id = ? LIMIT ?",
                            (r, i) -> new Entry(r.getUuid("post_id"), r.getInstant("created_at")), topicId, limit)
                    : cql.query("SELECT post_id, created_at FROM posts_by_topic WHERE topic_id = ? "
                                    + "AND (created_at, post_id) < (?, ?) LIMIT ?",
                            (r, i) -> new Entry(r.getUuid("post_id"), r.getInstant("created_at")),
                            topicId, after.time().toInstant(ZoneOffset.UTC), after.id(), limit);
            merged.addAll(rows);
        }
        // Same order as the clustering key: created_at DESC, then post_id DESC
        // (Cassandra compares timeuuid-less uuids as bytes = their hex text).
        merged.sort(Comparator.comparing(Entry::createdAt).thenComparing(e -> e.postId().toString()).reversed());
        return merged.size() > limit ? new ArrayList<>(merged.subList(0, limit)) : merged;
    }
}
