package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.enums.UserActivityType;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityLikesPageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityTypePageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateEntity;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewStateRepository;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.cassandra.repository.SaveByUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;

/**
 * Reads of Your Activity v2: one category page, and the hub counts (docs/activity/ACTIVITY_API.md).
 *
 * <p><b>Paging.</b> Keyset only. A page reads {@code limit + 1} matching rows, so {@code nextCursor} is null on the
 * last page. The cursor is the last returned row's (time, clustering id); rows that share a millisecond continue with
 * a "same time, id after" query, so a page never skips or repeats a row. Rows the server drops on read (a comment that
 * no longer exists, a superseded view row, a like outside the type filter) cost scan budget: after
 * {@value #SCAN_BUDGET} rows the page ends early with a cursor at the last row read, so a request stays bounded.</p>
 *
 * <p><b>Searches</b> are de-duplicated by normalised term ({@link SearchTerms}), newest row wins, inside the requested
 * window. That needs every row of the window, so the newest {@value #SEARCH_WINDOW} rows of each search type are
 * read and paged in memory.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ActivityQueryService {

    public static final int DEFAULT_LIMIT = 30;
    public static final int MAX_LIMIT     = 60;
    public static final int COUNT_CAP     = 10_000;
    static final int SCAN_BUDGET   = 1_000;
    static final int MAX_CHUNK     = 200;
    static final int SEARCH_WINDOW = 2_000;
    static final int IN_CHUNK      = 100;

    /** Open bounds of a time window (Cassandra timestamps are epoch milliseconds). */
    static final Instant MIN_TIME = Instant.EPOCH;
    static final Instant MAX_TIME = Instant.parse("3000-01-01T00:00:00Z");

    static final List<String> SEARCH_TYPES =
            List.of(UserActivityType.GLOBAL_SEARCH.name(), UserActivityType.HASHTAG_SEARCH.name());

    private final ActivityCursor               cursors;
    private final ActivityViewByUserRepository viewTimes;
    private final ActivityViewStateRepository  viewStates;
    private final ActivityLikesPageRepository  likes;
    private final ActivityTypePageRepository   typePages;
    private final SaveByUserRepository         saves;
    private final CommentLookupRepository      commentLookups;
    private final CommentByPostRepository      comments;
    private final ReplyByCommentRepository     replies;
    private final PostByIdRepository           posts;
    private final ActivityContentResolver      resolver;
    private final ActivitySettingsService      settings;
    private final ActivityRedisState           redisState;

    /** Raw query parameters, validated here. */
    public record ListRequest(String cursor, Integer limit, String type, String from, String to, String sort) {}

    // ══════════════════════════════════════════════════════════════════════
    //  GET /{category}
    // ══════════════════════════════════════════════════════════════════════

    public ActivityDtos.Page list(UUID userId, ActivityCategory c, ListRequest r) {
        long started = System.nanoTime();
        int limit = clampLimit(r.limit());
        int sort = parseSortMode(r.sort());
        if (sort == ActivityCursor.SORT_RELEVANT && c != ActivityCategory.REELS && c != ActivityCategory.POSTS) {
            throw ActivityErrors.invalidRange("sort=relevant is only for reels and posts.");
        }
        boolean asc = sort == ActivityCursor.SORT_ASC;
        String type = parseType(c, r.type());
        Instant from = parseInstant(r.from(), "from", false);
        Instant to = parseInstant(r.to(), "to", true);
        if (from != null && to != null && !from.isBefore(to)) {
            throw ActivityErrors.invalidRange("from must be before to.");
        }
        ActivityCursor.Filters filters = new ActivityCursor.Filters(c, type, from, to, sort);
        ActivityCursor.Position start = cursors.decode(userId, filters, r.cursor());
        Instant lo = from == null ? MIN_TIME : from;
        Instant hi = to == null ? MAX_TIME : to;

        Page page = switch (c) {
            case REELS, POSTS -> sort == ActivityCursor.SORT_RELEVANT
                    ? mostEngaged(viewSource(userId, c.viewContentType()).page(lo, hi, false, ENGAGED_WINDOW), start, limit,
                            rows -> mapViews(userId, c, rows))
                    : scan(lo, hi, start, asc, limit, viewSource(userId, c.viewContentType()),
                    rows -> mapViews(userId, c, rows));
            case LIKES -> scan(lo, hi, start, asc, limit, likeSource(userId), rows -> mapLikes(userId, type, rows));
            case COMMENTS -> scan(lo, hi, start, asc, limit,
                    typeSource(userId, UserActivityType.POST_COMMENT.name()), rows -> mapComments(userId, rows));
            case SEARCHES -> searches(userId, type, lo, hi, start, asc, limit);
            case MY_POSTS, MY_COMMENTS, MY_LIKES -> throw ActivityErrors.notFound();   // served by ManageQueryService
        };
        String next = page.next == null ? null : cursors.encode(userId, filters, page.next);
        log.debug("[ACTIVITY] list {} user={} items={} scanned={} more={} in {} ms", c.key(), userId,
                page.items.size(), page.scanned, next != null, (System.nanoTime() - started) / 1_000_000);
        return new ActivityDtos.Page(page.items, next, ActivityHttp.iso(Instant.now()));
    }

    static int clampLimit(Integer limit) {
        if (limit == null) return DEFAULT_LIMIT;
        return Math.max(1, Math.min(MAX_LIMIT, limit));
    }

    static boolean parseSort(String sort) {
        return parseSortMode(sort) == ActivityCursor.SORT_ASC;
    }

    /** desc (default), asc, or relevant ("Most engaged"). Anything else is a 400, never a silent default. */
    static int parseSortMode(String sort) {
        if (sort == null || sort.isBlank() || "desc".equalsIgnoreCase(sort.trim())) return ActivityCursor.SORT_DESC;
        if ("asc".equalsIgnoreCase(sort.trim())) return ActivityCursor.SORT_ASC;
        if ("relevant".equalsIgnoreCase(sort.trim())) return ActivityCursor.SORT_RELEVANT;
        throw ActivityErrors.invalidRange("sort must be desc, asc or relevant.");
    }

    // ── Most engaged (docs/fixes/BRIEF.md §5.4) ─────────────────────────────

    /** Views ranked per page: the newest this many in the date range (one partition read, no ALLOW FILTERING growth). */
    static final int ENGAGED_WINDOW = 1000;

    /** Recent AND watched again AND finished: days since 1970 + 2·ln(views) + 1 if completed. Quantized to 1e-9, so a
     *  cursor (which carries it as a long) compares exactly with a recomputed score. */
    static long engagement(Instant lastViewedAt, Integer viewCount, Boolean completed) {
        double days = lastViewedAt.toEpochMilli() / 86_400_000.0;
        double s = days + 2.0 * Math.log(Math.max(1, viewCount == null ? 1 : viewCount)) + (Boolean.TRUE.equals(completed) ? 1 : 0);
        return Math.round(s * 1e9);
    }

    /**
     * Ranks the window by (score desc, content id desc), continues strictly after {@code start}, and maps only the
     * rows it needs (limit + 1 items) — content is never looked up for the whole window. One row per content (the
     * newest view wins). The next cursor is the last item's (score, id).
     */
    static Page mostEngaged(List<ActivityViewByUserEntity> window, ActivityCursor.Position start, int limit,
                            Function<List<ActivityViewByUserEntity>, List<ActivityDtos.Item>> mapper) {
        record Ranked(ActivityViewByUserEntity row, long score) {}
        Map<UUID, Ranked> byContent = new LinkedHashMap<>();
        for (ActivityViewByUserEntity r : window) {
            if (r.getContentId() == null || r.getLastViewedAt() == null) continue;
            byContent.putIfAbsent(r.getContentId(), new Ranked(r, engagement(r.getLastViewedAt(), r.getViewCount(), r.getCompleted())));
        }
        List<Ranked> ranked = new ArrayList<>(byContent.values());
        ranked.sort(Comparator.comparingLong(Ranked::score).reversed()
                .thenComparing(x -> x.row().getContentId().toString(), Comparator.reverseOrder()));
        int i = 0;
        if (start != null) {
            long s = start.at().toEpochMilli();
            String tie = start.tie().toString();
            while (i < ranked.size()) {
                Ranked x = ranked.get(i);
                if (x.score() < s || (x.score() == s && x.row().getContentId().toString().compareTo(tie) < 0)) break;
                i++;
            }
        }
        List<ActivityDtos.Item> items = new ArrayList<>(limit);
        ActivityCursor.Position lastItem = null;
        int scanned = 0;
        Set<String> seen = new HashSet<>();
        while (i < ranked.size()) {
            List<Ranked> slice = ranked.subList(i, Math.min(ranked.size(), i + limit + 1));
            List<ActivityDtos.Item> mapped = mapper.apply(slice.stream().map(Ranked::row).toList());
            for (int k = 0; k < slice.size(); k++) {
                ActivityDtos.Item it = k < mapped.size() ? mapped.get(k) : null;
                scanned++;
                if (it == null || !seen.add(it.id())) continue;
                if (items.size() == limit) return new Page(items, lastItem, scanned);      // one more exists
                items.add(it);
                Ranked x = slice.get(k);
                lastItem = new ActivityCursor.Position(Instant.ofEpochMilli(x.score()), x.row().getContentId());
            }
            i += slice.size();
        }
        return new Page(items, null, scanned);
    }

    static String parseType(ActivityCategory c, String type) {
        if (type == null || type.isBlank()) return null;
        String t = type.trim().toLowerCase(Locale.ROOT);
        if (!c.types().contains(t)) throw ActivityErrors.invalidRange("Unknown type for this category.");
        return t;
    }

    /** ISO-8601 instant (or offset date-time), held to Cassandra's millisecond. {@code to} rounds up, so it stays exclusive. */
    static Instant parseInstant(String raw, String name, boolean roundUp) {
        if (raw == null || raw.isBlank()) return null;
        Instant t;
        try {
            t = Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            try {
                t = OffsetDateTime.parse(raw.trim()).toInstant();
            } catch (DateTimeParseException e2) {
                throw ActivityErrors.invalidRange(name + " must be an ISO-8601 instant.");
            }
        }
        Instant ms = t.truncatedTo(ChronoUnit.MILLIS);
        if (roundUp && ms.isBefore(t)) ms = ms.plusMillis(1);
        if (ms.isBefore(MIN_TIME) || ms.isAfter(MAX_TIME)) throw ActivityErrors.invalidRange(name + " is out of range.");
        return ms;
    }

    // ── the keyset scanner ───────────────────────────────────────────────

    /** One table's keyset reads, in its clustering order (desc) or the mirror (asc). */
    interface Source<R> {
        /** Rows with {@code from <= time < to}, first {@code n} in sort order. */
        List<R> page(Instant from, Instant to, boolean asc, int n);
        /** Rows at exactly {@code at} that come after {@code tie} in sort order. */
        List<R> ties(Instant at, UUID tie, boolean asc, int n);
        ActivityCursor.Position position(R row);
    }

    record Page(List<ActivityDtos.Item> items, ActivityCursor.Position next, int scanned) {}

    /**
     * Reads rows after {@code start} until {@code limit + 1} map to an item, the table is exhausted, or the scan budget
     * is spent. {@code mapper} returns a list aligned with its input; null = drop the row.
     */
    static <R> Page scan(Instant from, Instant to, ActivityCursor.Position start, boolean asc, int limit,
                         Source<R> src, Function<List<R>, List<ActivityDtos.Item>> mapper) {
        List<ActivityDtos.Item> items = new ArrayList<>(limit);
        Set<String> seen = new HashSet<>();
        ActivityCursor.Position pos = start, lastItem = null;
        int scanned = 0;
        int chunk = limit + 1;
        while (true) {
            List<R> rows = fetch(src, from, to, pos, asc, chunk);
            List<ActivityDtos.Item> mapped = rows.isEmpty() ? List.of() : mapper.apply(rows);
            for (int i = 0; i < rows.size(); i++) {
                ActivityCursor.Position p = src.position(rows.get(i));
                ActivityDtos.Item it = i < mapped.size() ? mapped.get(i) : null;
                if (it != null && seen.add(it.id())) {
                    if (items.size() == limit) return new Page(items, lastItem, scanned);   // the (limit+1)th: more exist
                    items.add(it);
                    lastItem = p;
                }
                pos = p;
                scanned++;
            }
            if (rows.size() < chunk) return new Page(items, null, scanned);                // table exhausted
            if (scanned >= SCAN_BUDGET) return new Page(items, pos, scanned);             // bounded: continue later
            chunk = Math.min(chunk * 2, MAX_CHUNK);
        }
    }

    static <R> List<R> fetch(Source<R> src, Instant from, Instant to, ActivityCursor.Position pos, boolean asc, int n) {
        if (pos == null) return from.isBefore(to) ? src.page(from, to, asc, n) : List.of();
        List<R> out = new ArrayList<>(src.ties(pos.at(), pos.tie(), asc, n));
        if (out.size() < n) {
            if (!asc) {
                Instant hi = pos.at().isBefore(to) ? pos.at() : to;            // strictly older than the cursor
                if (from.isBefore(hi)) out.addAll(src.page(from, hi, false, n - out.size()));
            } else {
                Instant lo = pos.at().plusMillis(1);                           // strictly newer than the cursor
                if (lo.isBefore(from)) lo = from;
                if (lo.isBefore(to)) out.addAll(src.page(lo, to, true, n - out.size()));
            }
        }
        return out;
    }

    // ── sources ──────────────────────────────────────────────────────────

    private Source<ActivityViewByUserEntity> viewSource(UUID userId, String contentType) {
        return new Source<>() {
            public List<ActivityViewByUserEntity> page(Instant f, Instant t, boolean asc, int n) {
                return asc ? viewTimes.pageAsc(userId, contentType, f, t, n) : viewTimes.pageDesc(userId, contentType, f, t, n);
            }
            public List<ActivityViewByUserEntity> ties(Instant at, UUID tie, boolean asc, int n) {
                return asc ? viewTimes.tiesAsc(userId, contentType, at, tie, n) : viewTimes.tiesDesc(userId, contentType, at, tie, n);
            }
            public ActivityCursor.Position position(ActivityViewByUserEntity r) {
                return new ActivityCursor.Position(r.getLastViewedAt(), r.getContentId());
            }
        };
    }

    private Source<ReactionByUserEntity> likeSource(UUID userId) {
        return new Source<>() {
            public List<ReactionByUserEntity> page(Instant f, Instant t, boolean asc, int n) {
                return asc ? likes.pageAsc(userId, f, t, n) : likes.pageDesc(userId, f, t, n);
            }
            public List<ReactionByUserEntity> ties(Instant at, UUID tie, boolean asc, int n) {
                return asc ? likes.tiesAsc(userId, at, tie, n) : likes.tiesDesc(userId, at, tie, n);
            }
            public ActivityCursor.Position position(ReactionByUserEntity r) {
                return new ActivityCursor.Position(r.getCreatedAt(), r.getPostId());
            }
        };
    }

    private Source<UserActivityByTypeEntity> typeSource(UUID userId, String activityType) {
        return new Source<>() {
            public List<UserActivityByTypeEntity> page(Instant f, Instant t, boolean asc, int n) {
                return asc ? typePages.pageAsc(userId, activityType, f, t, n) : typePages.pageDesc(userId, activityType, f, t, n);
            }
            public List<UserActivityByTypeEntity> ties(Instant at, UUID tie, boolean asc, int n) {
                return asc ? typePages.tiesAsc(userId, activityType, at, tie, n) : typePages.tiesDesc(userId, activityType, at, tie, n);
            }
            public ActivityCursor.Position position(UserActivityByTypeEntity r) {
                return new ActivityCursor.Position(r.getCreatedAt(), r.getActivityId());
            }
        };
    }

    // ── mappers ──────────────────────────────────────────────────────────

    /** A time row is listed only when its state row points at it; older copies left by a move are dropped. */
    List<ActivityDtos.Item> mapViews(UUID userId, ActivityCategory c, List<ActivityViewByUserEntity> rows) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (ActivityViewByUserEntity r : rows) ids.add(r.getContentId());
        Map<UUID, ActivityViewStateEntity> states = new HashMap<>();
        for (ActivityViewStateEntity s : viewStates.findAllByUserIdAndContentTypeAndContentIdIn(
                userId, c.viewContentType(), ids)) {
            states.put(s.getContentId(), s);
        }
        List<UUID> live = new ArrayList<>();
        for (ActivityViewByUserEntity r : rows) {
            ActivityViewStateEntity s = states.get(r.getContentId());
            if (s != null && Objects.equals(s.getLastViewedAt(), r.getLastViewedAt())) live.add(r.getContentId());
        }
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(userId, live);
        List<ActivityDtos.Item> out = new ArrayList<>(rows.size());
        for (ActivityViewByUserEntity r : rows) {
            ActivityViewStateEntity s = states.get(r.getContentId());
            if (s == null || !Objects.equals(s.getLastViewedAt(), r.getLastViewedAt())) { out.add(null); continue; }
            ActivityContentResolver.Resolved res = resolved.get(r.getContentId());
            String id = r.getContentId().toString();
            if (res == null || !res.available()) {
                out.add(ActivityDtos.Item.unavailable(id, c, r.getLastViewedAt(), null));
            } else {
                ActivityDtos.View view = new ActivityDtos.View(
                        s.getViewCount() == null ? 1 : s.getViewCount(),
                        s.getWatchMs() == null ? 0L : s.getWatchMs(),
                        Boolean.TRUE.equals(s.getCompleted()));
                out.add(ActivityDtos.Item.available(id, c, r.getLastViewedAt(), res.content(), view, null, null));
            }
        }
        return out;
    }

    /**
     * Current likes. With a type filter the post's stored type decides, so a filtered list can still hold placeholders
     * (the type is the user's own like, not content); a like whose post row is gone entirely has no type and only
     * appears unfiltered.
     */
    List<ActivityDtos.Item> mapLikes(UUID userId, String type, List<ReactionByUserEntity> rows) {
        List<UUID> ids = new ArrayList<>(rows.size());
        for (ReactionByUserEntity r : rows) ids.add(r.getPostId());
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(userId, ids);
        List<ActivityDtos.Item> out = new ArrayList<>(rows.size());
        for (ReactionByUserEntity r : rows) {
            ActivityContentResolver.Resolved res = resolved.get(r.getPostId());
            if (type != null && (res == null || !type.equals(res.kind()))) { out.add(null); continue; }
            String id = r.getPostId().toString();
            out.add(res == null || !res.available()
                    ? ActivityDtos.Item.unavailable(id, ActivityCategory.LIKES, r.getCreatedAt(), null)
                    : ActivityDtos.Item.available(id, ActivityCategory.LIKES, r.getCreatedAt(), res.content(), null, null, null));
        }
        return out;
    }

    static final int COMMENT_TEXT_MAX = 300;

    /** The user's comments that still exist, joined to the live comment row; parent post as content. */
    List<ActivityDtos.Item> mapComments(UUID userId, List<UserActivityByTypeEntity> rows) {
        Set<UUID> commentIds = new LinkedHashSet<>();
        for (UserActivityByTypeEntity r : rows) if (r.getCommentId() != null) commentIds.add(r.getCommentId());
        Map<UUID, CommentLookupEntity> lookups = new HashMap<>();
        if (!commentIds.isEmpty()) commentLookups.findAllById(commentIds).forEach(l -> lookups.put(l.getCommentId(), l));

        Map<UUID, ActivityDtos.CommentRef> live = new HashMap<>();
        Set<UUID> postIds = new LinkedHashSet<>();
        for (UUID id : commentIds) {
            CommentLookupEntity l = lookups.get(id);
            if (l == null || !userId.equals(l.getAuthorId())) continue;
            String text = liveText(l);
            if (text == null) continue;
            live.put(id, new ActivityDtos.CommentRef(id.toString(),
                    Objects.requireNonNullElse(ActivityContentResolver.snippet(text, COMMENT_TEXT_MAX), ""),
                    l.getPostId() == null ? null : l.getPostId().toString(),
                    l.getParentId() == null ? null : l.getParentId().toString()));
            if (l.getPostId() != null) postIds.add(l.getPostId());
        }
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(userId, postIds);
        List<ActivityDtos.Item> out = new ArrayList<>(rows.size());
        for (UserActivityByTypeEntity r : rows) {
            ActivityDtos.CommentRef ref = r.getCommentId() == null ? null : live.get(r.getCommentId());
            if (ref == null) { out.add(null); continue; }
            CommentLookupEntity l = lookups.get(r.getCommentId());
            ActivityContentResolver.Resolved res = l.getPostId() == null ? null : resolved.get(l.getPostId());
            out.add(res == null || !res.available()
                    ? ActivityDtos.Item.unavailable(ref.id(), ActivityCategory.COMMENTS, r.getCreatedAt(), ref)
                    : ActivityDtos.Item.available(ref.id(), ActivityCategory.COMMENTS, r.getCreatedAt(),
                            res.content(), null, ref, null));
        }
        return out;
    }

    /** The comment's current text, "" for a media-only comment, or null when the comment no longer exists. */
    private String liveText(CommentLookupEntity l) {
        if (Boolean.TRUE.equals(l.getReply())) {
            if (l.getParentId() == null) return null;
            return replies.findRow(l.getParentId(), l.getCreatedAt(), l.getCommentId())
                    .filter(x -> !Boolean.TRUE.equals(x.getDeleted()))
                    .map(ReplyByCommentEntity::getTextContent).map(t -> t == null ? "" : t).orElse(null);
        }
        if (l.getPostId() == null) return null;
        return comments.findRow(l.getPostId(), l.getCreatedAt(), l.getCommentId())
                .filter(x -> !Boolean.TRUE.equals(x.getDeleted()))
                .map(CommentByPostEntity::getTextContent).map(t -> t == null ? "" : t).orElse(null);
    }

    // ── searches (in-memory window) ──────────────────────────────────────

    private Page searches(UUID userId, String type, Instant from, Instant to, ActivityCursor.Position start,
                          boolean asc, int limit) {
        List<String> types = type == null ? SEARCH_TYPES
                : List.of("hashtag".equals(type) ? UserActivityType.HASHTAG_SEARCH.name() : UserActivityType.GLOBAL_SEARCH.name());
        List<UserActivityByTypeEntity> rows = new ArrayList<>();
        for (String t : types) rows.addAll(typePages.pageDesc(userId, t, from, to, SEARCH_WINDOW));
        List<UserActivityByTypeEntity> unique = newestPerTerm(rows);
        Comparator<UserActivityByTypeEntity> order = searchOrder(asc);
        unique.sort(order);

        int i = 0;
        if (start != null) {
            while (i < unique.size() && compare(unique.get(i), start, asc) <= 0) i++;
        }
        List<ActivityDtos.Item> items = new ArrayList<>(limit);
        ActivityCursor.Position last = null;
        for (; i < unique.size() && items.size() < limit; i++) {
            UserActivityByTypeEntity r = unique.get(i);
            items.add(ActivityDtos.Item.available(r.getActivityId().toString(), ActivityCategory.SEARCHES,
                    r.getCreatedAt(), null, null, null,
                    new ActivityDtos.SearchRef(r.getQuery(), searchKind(r.getActivityType()))));
            last = new ActivityCursor.Position(r.getCreatedAt(), r.getActivityId());
        }
        return new Page(items, i < unique.size() ? last : null, rows.size());
    }

    /** One row per normalised term: the newest. Rows without a term are dropped. */
    static List<UserActivityByTypeEntity> newestPerTerm(List<UserActivityByTypeEntity> rows) {
        Map<String, UserActivityByTypeEntity> best = new HashMap<>();
        Comparator<UserActivityByTypeEntity> newestFirst = searchOrder(false);
        for (UserActivityByTypeEntity r : rows) {
            if (r.getQuery() == null || r.getCreatedAt() == null || r.getActivityId() == null) continue;
            String k = SearchTerms.key(r.getQuery());
            if (k.isEmpty() || "#".equals(k)) continue;
            best.merge(k, r, (a, b) -> newestFirst.compare(a, b) <= 0 ? a : b);
        }
        return new ArrayList<>(best.values());
    }

    /** Newest first: time descending, then id ascending (as text). Ascending is the exact mirror. */
    static Comparator<UserActivityByTypeEntity> searchOrder(boolean asc) {
        Comparator<UserActivityByTypeEntity> desc = Comparator
                .comparing(UserActivityByTypeEntity::getCreatedAt, Comparator.reverseOrder())
                .thenComparing(r -> r.getActivityId().toString());
        return asc ? desc.reversed() : desc;
    }

    private static int compare(UserActivityByTypeEntity r, ActivityCursor.Position p, boolean asc) {
        int c = p.at().compareTo(r.getCreatedAt());                            // desc: newer rows first
        if (c == 0) c = r.getActivityId().toString().compareTo(p.tie().toString());
        return asc ? -c : c;
    }

    static String searchKind(String activityType) {
        return UserActivityType.HASHTAG_SEARCH.name().equals(activityType) ? "hashtag" : "text";
    }

    // ══════════════════════════════════════════════════════════════════════
    //  GET /summary
    // ══════════════════════════════════════════════════════════════════════

    public ActivityDtos.Summary summary(UUID userId) {
        Map<String, Long> counts = redisState.cachedCounts(userId).orElseGet(() -> computeCounts(userId));
        ActivityDtos.Settings s = settings.get(userId);
        return new ActivityDtos.Summary(counts, COUNT_CAP, s.historyPaused(), s.autoDeleteDays(),
                ActivityHttp.iso(Instant.now()));
    }

    Map<String, Long> computeCounts(UUID userId) {
        long started = System.nanoTime();
        Map<String, Long> out = new LinkedHashMap<>();
        boolean complete = true;
        complete &= count(out, "reels", () -> viewStates.listType(userId, "reel", COUNT_CAP).size());
        complete &= count(out, "posts", () -> viewStates.listType(userId, "post", COUNT_CAP).size());
        complete &= count(out, "likes", () -> likes.newest(userId, COUNT_CAP).size());
        complete &= count(out, "comments", () -> liveCommentCount(userId));
        complete &= count(out, "saves", () -> saves.firstPage(userId, COUNT_CAP).size());
        complete &= count(out, "searches", () -> uniqueSearchTerms(userId));
        if (complete) redisState.cacheCounts(userId, out);
        log.debug("[ACTIVITY] counts user={} complete={} in {} ms", userId, complete,
                (System.nanoTime() - started) / 1_000_000);
        return out;
    }

    private static boolean count(Map<String, Long> out, String key, java.util.function.IntSupplier n) {
        try {
            out.put(key, (long) Math.min(COUNT_CAP, n.getAsInt()));
            return true;
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY] count {} failed: {}", key, e.getClass().getSimpleName());
            return false;
        }
    }

    /** Comments of the user that still exist: lookup row present and theirs, post row present and not deleted. */
    int liveCommentCount(UUID userId) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (UserActivityByTypeEntity r : typePages.newest(userId, UserActivityType.POST_COMMENT.name(), COUNT_CAP)) {
            if (r.getCommentId() != null) ids.add(r.getCommentId());
        }
        if (ids.isEmpty()) return 0;
        List<CommentLookupEntity> mine = new ArrayList<>();
        for (List<UUID> chunk : chunks(ids)) {
            commentLookups.findAllById(chunk).forEach(l -> { if (userId.equals(l.getAuthorId())) mine.add(l); });
        }
        Set<UUID> postIds = new LinkedHashSet<>();
        for (CommentLookupEntity l : mine) if (l.getPostId() != null) postIds.add(l.getPostId());
        Map<UUID, PostByIdEntity> livePosts = new HashMap<>();
        for (List<UUID> chunk : chunks(postIds)) {
            posts.findAllById(chunk).forEach(p -> {
                if (!"DELETED".equals(p.getStatus())) livePosts.put(p.getId(), p);
            });
        }
        int n = 0;
        for (CommentLookupEntity l : mine) if (l.getPostId() != null && livePosts.containsKey(l.getPostId())) n++;
        return n;
    }

    int uniqueSearchTerms(UUID userId) {
        List<UserActivityByTypeEntity> rows = new ArrayList<>();
        for (String t : SEARCH_TYPES) rows.addAll(typePages.newest(userId, t, SEARCH_WINDOW));
        return newestPerTerm(rows).size();
    }

    static List<List<UUID>> chunks(Collection<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        List<UUID> cur = new ArrayList<>(IN_CHUNK);
        for (UUID id : ids) {
            cur.add(id);
            if (cur.size() == IN_CHUNK) { out.add(cur); cur = new ArrayList<>(IN_CHUNK); }
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }
}
