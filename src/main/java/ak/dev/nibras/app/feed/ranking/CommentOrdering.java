package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.core.CommentPolicy;
import ak.dev.nibras.app.feed.core.LanguageDetector;
import ak.dev.nibras.app.feed.core.SocialModels.CommentSignals;
import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/**
 * The comment thread under a post, ordered per spec §5.4: <b>Most relevant</b> (the viewer's friends first, then the
 * post author, then by comment quality), <b>Newest</b>, or the legacy chronological order. Relevance scans a bounded
 * window of the newest comments (it is a ranking, not an archive) and pages through it by offset.
 */
@Slf4j
@Service
public class CommentOrdering {

    private static final int WINDOW = 120;

    private final CommentByPostRepository comments;
    private final CommentCounterRepository counters;
    private final RelationshipService relationships;
    private final EligibilityService eligibility;

    public CommentOrdering(CommentByPostRepository comments, CommentCounterRepository counters,
                           RelationshipService relationships, EligibilityService eligibility) {
        this.comments = comments; this.counters = counters; this.relationships = relationships; this.eligibility = eligibility;
    }

    /** Newest first, keyset-paged by creation time. */
    public List<CommentByPostEntity> newest(UUID postId, Instant before, int limit) {
        List<CommentByPostEntity> rows = comments.newestPage(postId, Math.min(WINDOW * 2, Math.max(limit * 3, limit)));
        List<CommentByPostEntity> out = new ArrayList<>(limit);
        for (CommentByPostEntity r : rows) {
            if (before != null && !r.getCreatedAt().isBefore(before)) continue;
            out.add(r);
            if (out.size() >= limit) break;
        }
        return out;
    }

    /** Most relevant first; {@code offset} pages through the scanned window. */
    public List<CommentByPostEntity> relevant(UUID viewer, UUID postId, UUID postAuthor, int offset, int limit) {
        List<CommentByPostEntity> rows;
        try { rows = comments.newestPage(postId, WINDOW); } catch (Exception e) { return List.of(); }
        if (rows.isEmpty()) return List.of();

        Set<UUID> authors = new HashSet<>();
        rows.forEach(r -> { if (r.getAuthorId() != null) authors.add(r.getAuthorId()); });
        var graph = relationships.graphOf(viewer);
        var actors = relationships.resolve(graph, authors);
        ViewerFilter filter = eligibility.filterFor(viewer);
        Map<UUID, CommentCounterEntity> counts = new HashMap<>();
        try { counters.findAllById(rows.stream().map(CommentByPostEntity::getCommentId).toList()).forEach(c -> counts.put(c.getCommentId(), c)); }
        catch (Exception ignored) { }

        record Ranked(CommentByPostEntity row, double score) { }
        List<Ranked> ranked = new ArrayList<>(rows.size());
        for (CommentByPostEntity r : rows) {
            if (Boolean.TRUE.equals(r.getDeleted()) || filter.blocked().contains(r.getAuthorId()) || filter.muted().contains(r.getAuthorId())) continue;
            String text = r.getTextContent() == null ? "" : r.getTextContent();
            CommentCounterEntity cc = counts.get(r.getCommentId());
            int likes = cc == null || cc.getReactionCount() == null ? 0 : (int) Math.max(0, cc.getReactionCount());
            int replies = cc == null || cc.getReplyCount() == null ? 0 : (int) Math.max(0, cc.getReplyCount());
            double q = CommentPolicy.quality(new CommentSignals(text.length(), replies, likes,
                    r.getAuthorId() != null && r.getAuthorId().equals(postAuthor), true, QualityRisk.estimate(text), 0));
            var actor = actors.get(r.getAuthorId());
            double social = actor == null ? 0 : 10.0 + 5.0 * actor.strength();          // friends first, strongest first
            double own = viewer.equals(r.getAuthorId()) ? 3.0 : 0;                       // your own comment is easy to find
            double byAuthor = r.getAuthorId() != null && r.getAuthorId().equals(postAuthor) ? 2.0 : 0;
            ranked.add(new Ranked(r, social + own + byAuthor + q));
        }
        ranked.sort(Comparator.comparingDouble(Ranked::score).reversed()
                .thenComparing(x -> x.row().getCreatedAt(), Comparator.reverseOrder()));
        int from = Math.min(Math.max(0, offset), ranked.size());
        int to = Math.min(ranked.size(), from + limit);
        List<CommentByPostEntity> out = new ArrayList<>(to - from);
        for (Ranked x : ranked.subList(from, to)) out.add(x.row());
        return out;
    }
}
