package ak.dev.nibras.app.post.comments;

import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import ak.dev.nibras.app.post.comments.CommentCursor.Key;
import ak.dev.nibras.app.post.comments.CommentCursor.Scope;
import ak.dev.nibras.app.post.comments.CommentCursor.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

/**
 * Sorted, filtered comment pages (docs/fixes/BRIEF.md §5.3, §6) over Cassandra {@code comments_by_post}
 * (PK {@code (post_id, created_at, comment_id)}, ascending).
 *
 * <ul>
 *   <li><b>Oldest / Newest</b>: keyset on the tuple {@code (created_at, comment_id)} in either direction, so equal
 *   times never skip or repeat a row (edge case 12) and there is no OFFSET.</li>
 *   <li><b>Relevant</b>: score = days since 1970 + 1.5·ln(1 + likes + 2·replies), the same for every viewer, so it
 *   does not drift with time (§5.3). Cassandra cannot index a changing score, so the newest {@value #WINDOW}
 *   comments are ranked and paged by {@code [score, id]}. Older ones are reached with Oldest.</li>
 *   <li><b>Scope</b> following / mine is applied while scanning. A page that hits the scan cap ends early and its
 *   cursor points at the last row SCANNED, so the next page continues there and no row is skipped.</li>
 *   <li>Deleted rows, blocked or muted authors, and held comments of other people are never in any sort.</li>
 * </ul>
 */
@Service
public class CommentPager {

    static final int WINDOW = 500;
    static final int CHUNK = 100;
    static final int SCAN_CAP = 1000;
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 50;

    public record Page(List<CommentByPostEntity> rows, String nextCursor, boolean hasMore) {}

    /** A slice of the post's comments after {@code after} (exclusive) in the sort's direction; {@code after} null = start. */
    interface Source { List<CommentByPostEntity> next(CommentByPostEntity after, Key afterKey, int n); }

    private final CommentByPostRepository comments;
    private final CommentCounterRepository counters;
    private final RelationshipService relationships;
    private final EligibilityService eligibility;

    public CommentPager(CommentByPostRepository comments, CommentCounterRepository counters,
                        RelationshipService relationships, EligibilityService eligibility) {
        this.comments = comments; this.counters = counters; this.relationships = relationships; this.eligibility = eligibility;
    }

    public static int clampLimit(Integer limit) {
        return limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(MAX_LIMIT, limit));
    }

    public Page page(UUID viewer, UUID postId, Sort sort, Scope scope, int limit, String cursor) {
        Key start = CommentCursor.decode(cursor, sort, scope);
        Predicate<CommentByPostEntity> show = visibility(viewer, scope);
        if (sort == Sort.RELEVANT) {
            List<CommentByPostEntity> window = comments.newestPage(postId, WINDOW);
            return relevant(window, likesAndReplies(window), show, scope, start, limit);
        }
        Source src = sort == Sort.NEWEST
                ? (after, k, n) -> after == null && k == null ? comments.newestPage(postId, n)
                        : comments.beforeKey(postId, at(after, k), id(after, k), n)
                : (after, k, n) -> after == null && k == null ? comments.firstPage(postId, n)
                        : comments.afterKey(postId, at(after, k), id(after, k), n);
        return keyset(src, show, sort, scope, start, limit);
    }

    private static Instant at(CommentByPostEntity row, Key k) { return row != null ? row.getCreatedAt() : Instant.parse(k.a()); }
    private static UUID id(CommentByPostEntity row, Key k) { return row != null ? row.getCommentId() : UUID.fromString(k.id()); }

    /** Oldest / Newest: read chunks in key order, keep what this viewer may see, stop at the page size or the scan cap. */
    static Page keyset(Source src, Predicate<CommentByPostEntity> show, Sort sort, Scope scope, Key start, int limit) {
        List<CommentByPostEntity> out = new ArrayList<>(limit);
        CommentByPostEntity last = null;          // last row SCANNED
        Key from = start;
        int scanned = 0;
        while (true) {
            List<CommentByPostEntity> chunk = src.next(last, last == null ? from : null, CHUNK);
            for (int i = 0; i < chunk.size(); i++) {
                CommentByPostEntity r = chunk.get(i);
                last = r;
                scanned++;
                if (show.test(r)) out.add(r);
                if (out.size() == limit) {
                    boolean more = i + 1 < chunk.size() || chunk.size() == CHUNK;
                    return new Page(out, more ? CommentCursor.encode(sort, scope, timeKey(r)) : null, more);
                }
            }
            if (chunk.size() < CHUNK) return new Page(out, null, false);                 // the end of the thread
            if (scanned >= SCAN_CAP) return new Page(out, CommentCursor.encode(sort, scope, timeKey(last)), true);
        }
    }

    private static Key timeKey(CommentByPostEntity r) { return new Key(r.getCreatedAt().toString(), r.getCommentId().toString()); }

    /** The viewer-independent relevance score (§5.3). Finite for any count (edge case 29). */
    static double score(Instant createdAt, long likes, long replies) {
        double days = createdAt.getEpochSecond() / 86_400.0 + createdAt.getNano() / 86_400e9;
        return days + 1.5 * Math.log1p(Math.max(0, likes) + 2.0 * Math.max(0, replies));
    }

    record Ranked(CommentByPostEntity row, double score) {}

    static Page relevant(List<CommentByPostEntity> window, Map<UUID, long[]> counts, Predicate<CommentByPostEntity> show,
                         Scope scope, Key start, int limit) {
        List<Ranked> ranked = new ArrayList<>(window.size());
        for (CommentByPostEntity r : window) {
            if (!show.test(r)) continue;
            long[] c = counts.getOrDefault(r.getCommentId(), new long[]{0, 0});
            ranked.add(new Ranked(r, score(r.getCreatedAt(), c[0], c[1])));
        }
        Comparator<Ranked> order = Comparator.comparingDouble(Ranked::score).reversed()
                .thenComparing(x -> x.row().getCommentId().toString(), Comparator.reverseOrder());
        ranked.sort(order);
        int from = 0;
        if (start != null) {
            double s = Double.parseDouble(start.a());
            String id = start.id();
            while (from < ranked.size()) {                         // first row strictly after (score, id) in this order
                Ranked x = ranked.get(from);
                int c = Double.compare(x.score(), s);
                if (c < 0 || (c == 0 && x.row().getCommentId().toString().compareTo(id) < 0)) break;
                from++;
            }
        }
        int to = Math.min(ranked.size(), from + limit);
        List<CommentByPostEntity> out = new ArrayList<>(to - from);
        for (Ranked x : ranked.subList(from, to)) out.add(x.row());
        boolean more = to < ranked.size();
        String next = more ? CommentCursor.encode(Sort.RELEVANT, scope,
                new Key(Double.toString(ranked.get(to - 1).score()), ranked.get(to - 1).row().getCommentId().toString())) : null;
        return new Page(out, next, more);
    }

    private Map<UUID, long[]> likesAndReplies(List<CommentByPostEntity> rows) {
        Map<UUID, long[]> out = new HashMap<>();
        if (rows.isEmpty()) return out;
        try {
            for (CommentCounterEntity c : counters.findAllById(rows.stream().map(CommentByPostEntity::getCommentId).toList())) {
                out.put(c.getCommentId(), new long[]{
                        c.getReactionCount() == null ? 0 : c.getReactionCount(),
                        c.getReplyCount() == null ? 0 : c.getReplyCount()});
            }
        } catch (Exception ignored) { /* no counts: the score falls back to age */ }
        return out;
    }

    private Predicate<CommentByPostEntity> visibility(UUID viewer, Scope scope) {
        Set<UUID> hidden = new HashSet<>();
        if (viewer != null) {
            var f = eligibility.filterFor(viewer);
            hidden.addAll(f.blocked());
            hidden.addAll(f.muted());
        }
        Set<UUID> following = scope == Scope.FOLLOWING && viewer != null ? relationships.graphOf(viewer).following() : Set.of();
        return r -> {
            if (Boolean.TRUE.equals(r.getDeleted())) return false;
            UUID a = r.getAuthorId();
            if (a != null && hidden.contains(a)) return false;
            if (!heldVisible(r.getModerationStatus(), a, viewer)) return false;
            return switch (scope) {
                case ALL -> true;
                case MINE -> a != null && a.equals(viewer);
                case FOLLOWING -> a != null && following.contains(a);
            };
        };
    }

    /** The hydrator's rule, applied before paging so pages stay full: held comments are shown to their author only. */
    static boolean heldVisible(String status, UUID author, UUID viewer) {
        if (status == null || status.isBlank() || "APPROVED".equalsIgnoreCase(status)) return true;
        return author != null && author.equals(viewer);
    }
}
