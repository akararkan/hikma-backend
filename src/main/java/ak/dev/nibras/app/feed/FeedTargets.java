package ak.dev.nibras.app.feed;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Resolves the item a feed action is about — a POST (Cassandra), a RESEARCH paper or a QUESTION (PostgreSQL) — into the
 * few facts feedback and "Why am I seeing this?" need: author, first topic, entity type and whether it is published.
 *
 * <p>The feed ranks all three (research and question cards carry their own id in {@code postId}), so the same feedback
 * model applies to all of them. Ids are UUIDs and do not collide across the three stores, which lets a caller omit the
 * type: it is then detected in the order POST → RESEARCH → QUESTION. Posts behave exactly as before.</p>
 */
@Component
public class FeedTargets {

    public enum Type { POST, RESEARCH, QUESTION }

    /** A resolved feed item. {@code post} is set only for POST. */
    public record Target(UUID id, Type type, UUID authorId, Integer topicId, boolean published, String visibility,
                         boolean reel, Instant createdAt, PostByIdEntity post) {
        public String entityType() { return type.name(); }
    }

    private final PostByIdRepository posts;
    private final NamedParameterJdbcTemplate jdbc;

    public FeedTargets(PostByIdRepository posts, NamedParameterJdbcTemplate jdbc) { this.posts = posts; this.jdbc = jdbc; }

    /** Parses an optional client-sent type; null/blank = detect. */
    public static Type parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim().toUpperCase(Locale.ROOT);
        return switch (v) {
            case "POST", "REEL" -> Type.POST;
            case "RESEARCH", "PUBLICATION", "PAPER" -> Type.RESEARCH;
            case "QUESTION", "QNA", "Q_A" -> Type.QUESTION;
            default -> throw new BadRequestException("Unknown contentType.", "FEEDBACK_CONTENT_TYPE_INVALID");
        };
    }

    /** The item, or 404 ("Post not found." for posts — unchanged — and a neutral message for the others). */
    public Target require(UUID id, Type type) {
        return find(id, type).orElseThrow(() -> new ResourceNotFoundException(
                type == null || type == Type.POST ? "Post not found." : "Content not found."));
    }

    public Optional<Target> find(UUID id, Type type) {
        if (id == null) return Optional.empty();
        if (type == null || type == Type.POST) {
            Optional<Target> p = posts.findById(id).map(this::ofPost);
            if (p.isPresent() || type == Type.POST) return p;
        }
        if (type == null || type == Type.RESEARCH) {
            Optional<Target> r = research(id);
            if (r.isPresent() || type == Type.RESEARCH) return r;
        }
        return question(id);
    }

    private Target ofPost(PostByIdEntity p) {
        return new Target(p.getId(), Type.POST, p.getAuthorId(), p.getTopicId(), p.getStatus() == null || "PUBLISHED".equalsIgnoreCase(p.getStatus()),
                p.getVisibility(), "REEL".equals(p.getPostType()), p.getCreatedAt(), p);
    }

    private Optional<Target> research(UUID id) {
        List<Target> rows = jdbc.query("""
                SELECT r.id, r.researcher_id, r.status, r.visibility, r.deleted_at, r.published_at,
                       (SELECT rt.topic_id FROM research_topics rt WHERE rt.research_id = r.id ORDER BY rt.topic_id LIMIT 1) AS topic
                  FROM researches r WHERE r.id = :id
                """, new MapSqlParameterSource("id", id), (rs, i) -> new Target(id, Type.RESEARCH,
                rs.getObject("researcher_id", UUID.class), (Integer) rs.getObject("topic"),
                "PUBLISHED".equalsIgnoreCase(rs.getString("status")) && rs.getObject("deleted_at") == null && rs.getObject("published_at") != null,
                rs.getString("visibility"), false, instant(rs.getObject("published_at", LocalDateTime.class)), null));
        return rows.stream().findFirst();
    }

    private Optional<Target> question(UUID id) {
        List<Target> rows = jdbc.query("""
                SELECT q.id, q.author_id, q.status, q.deleted_at, q.published_at,
                       (SELECT qt.topic_id FROM question_topics qt WHERE qt.question_id = q.id ORDER BY qt.topic_id LIMIT 1) AS topic
                  FROM questions q WHERE q.id = :id
                """, new MapSqlParameterSource("id", id), (rs, i) -> new Target(id, Type.QUESTION,
                rs.getObject("author_id", UUID.class), (Integer) rs.getObject("topic"),
                List.of("OPEN", "ANSWERED", "PUBLISHED").contains(String.valueOf(rs.getString("status")).toUpperCase(Locale.ROOT))
                        && rs.getObject("deleted_at") == null && rs.getObject("published_at") != null,
                "PUBLIC", false, instant(rs.getObject("published_at", LocalDateTime.class)), null));
        return rows.stream().findFirst();
    }

    private static Instant instant(LocalDateTime t) { return t == null ? null : t.toInstant(ZoneOffset.UTC); }
}
