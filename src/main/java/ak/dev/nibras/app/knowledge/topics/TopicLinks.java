package ak.dev.nibras.app.knowledge.topics;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.repository.TopicRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Files research papers and questions under topics ({@code research_topics},
 * {@code question_topics}). Plain SQL: a link is a pair of ids, and every read
 * here serves a whole page of papers or questions at once.
 */
@Component
public class TopicLinks {

    /** Enough to place a paper precisely; more becomes tag soup. */
    public static final int MAX_TOPICS = 5;

    private final NamedParameterJdbcTemplate jdbc;
    private final TopicRepository topics;

    public TopicLinks(NamedParameterJdbcTemplate jdbc, @Lazy TopicRepository topics) {
        this.jdbc = jdbc;
        this.topics = topics;
    }

    public enum Kind {
        RESEARCH("research_topics", "research_id"),
        QUESTION("question_topics", "question_id");

        final String table;
        final String column;

        Kind(String table, String column) {
            this.table = table;
            this.column = column;
        }
    }

    /**
     * Checks a requested topic list: at most {@link #MAX_TOPICS}, every id an
     * approved, public, not-retired topic. Returns the ids de-duplicated in the
     * order given. {@code null} means "leave unchanged" and is returned as is.
     */
    public List<Integer> validate(List<Integer> requested) {
        if (requested == null) return null;
        List<Integer> ids = requested.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.size() > MAX_TOPICS) {
            throw new BadRequestException("Choose at most " + MAX_TOPICS + " topics.", "TOO_MANY_TOPICS");
        }
        if (ids.isEmpty()) return ids;
        Map<Integer, Topic> found = new HashMap<>();
        topics.findAllById(ids).forEach(t -> found.put(t.getId(), t));
        List<Integer> unusable = ids.stream()
                .filter(id -> found.get(id) == null || !found.get(id).isUsable())
                .toList();
        if (!unusable.isEmpty()) {
            throw new BadRequestException("These topics do not exist or are not available: " + unusable,
                    "TOPIC_NOT_AVAILABLE");
        }
        return ids;
    }

    /** Replaces the topics of one paper or question with {@code topicIds} (already validated). */
    @Transactional
    public void replace(Kind kind, UUID ownerId, List<Integer> topicIds) {
        var params = new MapSqlParameterSource("owner", ownerId);
        jdbc.update("DELETE FROM " + kind.table + " WHERE " + kind.column + " = :owner", params);
        if (topicIds == null || topicIds.isEmpty()) return;
        params.addValue("ids", topicIds.toArray(Integer[]::new));
        jdbc.update("INSERT INTO " + kind.table + " (" + kind.column + ", topic_id) "
                + "SELECT :owner, unnest(CAST(:ids AS integer[])) ON CONFLICT DO NOTHING", params);
    }

    /** Topics of many papers or questions, in one query for the links and one for the topics. */
    public Map<UUID, List<TopicRef>> refsFor(Kind kind, Collection<UUID> ownerIds) {
        if (ownerIds.isEmpty()) return Map.of();
        Map<UUID, List<Integer>> idsByOwner = new LinkedHashMap<>();
        jdbc.query("SELECT " + kind.column + ", topic_id FROM " + kind.table + " WHERE " + kind.column
                        + " = ANY(:owners) ORDER BY created_at, topic_id",
                new MapSqlParameterSource("owners", ownerIds.toArray(UUID[]::new)),
                rs -> {
                    idsByOwner.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                            .add(rs.getInt(2));
                });
        if (idsByOwner.isEmpty()) return Map.of();
        Set<Integer> topicIds = idsByOwner.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        Map<Integer, TopicRef> refs = new HashMap<>();
        topics.findAllById(topicIds).forEach(t -> refs.put(t.getId(), TopicRef.of(t)));
        Map<UUID, List<TopicRef>> out = new HashMap<>();
        idsByOwner.forEach((owner, ids) -> out.put(owner,
                ids.stream().map(refs::get).filter(Objects::nonNull).toList()));
        return out;
    }

    /** Published papers filed under any of {@code topicIds}. */
    public long countPublishedResearch(Collection<Integer> topicIds) {
        return count("""
                SELECT COUNT(*) FROM researches r
                WHERE r.status = 'PUBLISHED' AND r.deleted_at IS NULL
                  AND EXISTS (SELECT 1 FROM research_topics rt WHERE rt.research_id = r.id AND rt.topic_id = ANY(:ids))
                """, topicIds);
    }

    /** Live, publicly visible questions filed under any of {@code topicIds}. */
    public long countLiveQuestions(Collection<Integer> topicIds) {
        return count("""
                SELECT COUNT(*) FROM questions q
                WHERE q.deleted_at IS NULL AND (q.moderation_status IS NULL OR q.moderation_status = 'APPROVED')
                  AND EXISTS (SELECT 1 FROM question_topics qt WHERE qt.question_id = q.id AND qt.topic_id = ANY(:ids))
                """, topicIds);
    }

    private long count(String sql, Collection<Integer> topicIds) {
        if (topicIds.isEmpty()) return 0;
        Long n = jdbc.queryForObject(sql, new MapSqlParameterSource("ids", topicIds.toArray(Integer[]::new)), Long.class);
        return n == null ? 0 : n;
    }
}
