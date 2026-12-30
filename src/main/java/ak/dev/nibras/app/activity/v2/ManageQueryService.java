package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorEntity;
import ak.dev.nibras.app.activity.v2.cassandra.CommentByAuthorRepository;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserEntity;
import ak.dev.nibras.app.activity.v2.cassandra.CommentReactionByUserRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ActivityLikesPageRepository;
import ak.dev.nibras.app.activity.v2.cassandra.ManagePostsPageRepository;
import ak.dev.nibras.app.post.audience.PostAudience;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostMediaDto;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/**
 * Reads of the three manage tabs of Your activity (docs/activity-manage/PHASE1_BACKEND.md): Posts, Comments, Likes, and their counts.
 *
 * <p><b>Same engine as the history lists.</b> Keyset paging, {@code (time, id)} cursor signed with the caller's id
 * ({@link ActivityCursor}), {@code limit + 1} rows read so the last page has a null cursor, a scan budget so rows dropped on read
 * (a deleted comment, a purged post) cannot make one request unbounded. Posts (posts + stories) and Likes (post likes + comment
 * likes) merge two tables: rows are ordered {@code (time DESC, source, id)}, and the cursor carries the source of the last row, so a
 * page never repeats or skips a row even when two rows share a millisecond.</p>
 *
 * <p><b>Private.</b> Every query is keyed by the caller's id; there is no parameter that could name another user.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ManageQueryService {

    public static final int LIMIT = 30;
    public static final int COUNT_CAP = ActivityQueryService.COUNT_CAP;
    static final int SCAN_BUDGET = ActivityQueryService.SCAN_BUDGET;
    static final int MAX_CHUNK = ActivityQueryService.MAX_CHUNK;
    static final int CAPTION_MAX = ActivityContentResolver.CAPTION_MAX;
    static final int COMMENT_TEXT_MAX = 300;
    static final int LIKED_COMMENT_TEXT_MAX = 160;

    private final ActivityCursor                     cursors;
    private final ManagePostsPageRepository          postPages;
    private final StoryByAuthorRepository            stories;
    private final PostByIdRepository                 posts;
    private final CommentByAuthorRepository          commentPages;
    private final CommentLookupRepository            commentLookups;
    private final CommentByPostRepository            comments;
    private final ReplyByCommentRepository           replies;
    private final ActivityLikesPageRepository        likePages;
    private final CommentReactionByUserRepository    commentLikePages;
    private final ActivityContentResolver            resolver;
    private final PostHydrator                       hydrator;
    private final ActivityRedisState                 redisState;

    /** Raw query parameters, validated here. There is deliberately no user id in it. */
    public record ListRequest(String cursor, Integer limit, String type, String from, String to, String sort) {}

    // ══════════════════════════════════════════════════════════════════════
    //  the merge engine
    // ══════════════════════════════════════════════════════════════════════

    /** One row of one source. {@code src} is the source's rank in the merged order (0 first). */
    record Row(int src, Instant at, UUID id, Object e) {
        ActivityCursor.Position position() { return new ActivityCursor.Position(at, id, src); }
    }

    /** One table's keyset reads in its clustering order (desc) or the exact mirror (asc). */
    interface Part {
        List<Row> page(Instant from, Instant to, boolean asc, int n);
        List<Row> ties(Instant at, UUID tie, boolean asc, int n);
    }

    /** Parts ordered by rank; {@code after} yields the first {@code n} rows strictly after a position in the merged order. */
    static final class Merged {
        private final Map<Integer, Part> parts = new TreeMap<>();
        Merged add(int src, Part p) { parts.put(src, p); return this; }

        List<Row> after(ActivityCursor.Position pos, Instant from, Instant to, boolean asc, int n) {
            List<Row> all = new ArrayList<>();
            for (Map.Entry<Integer, Part> e : parts.entrySet()) {
                all.addAll(afterOne(e.getKey(), e.getValue(), pos, from, to, asc, n));
            }
            all.sort(order(asc));                                      // stable: a part's own order is kept
            return all.size() <= n ? all : new ArrayList<>(all.subList(0, n));
        }

        private static List<Row> afterOne(int src, Part p, ActivityCursor.Position pos, Instant from, Instant to,
                                          boolean asc, int n) {
            if (pos == null) return from.isBefore(to) ? p.page(from, to, asc, n) : List.of();
            List<Row> out = new ArrayList<>();
            if (src == pos.src()) {
                out.addAll(p.ties(pos.at(), pos.tie(), asc, n));       // same time, id after
            } else if (asc ? src < pos.src() : src > pos.src()) {
                out.addAll(p.page(pos.at(), pos.at().plusMillis(1), asc, n));   // same time, a source that sorts after
            }
            if (out.size() < n) {
                if (!asc) {
                    Instant hi = pos.at().isBefore(to) ? pos.at() : to;       // strictly older than the cursor
                    if (from.isBefore(hi)) out.addAll(p.page(from, hi, false, n - out.size()));
                } else {
                    Instant lo = pos.at().plusMillis(1);                      // strictly newer than the cursor
                    if (lo.isBefore(from)) lo = from;
                    if (lo.isBefore(to)) out.addAll(p.page(lo, to, true, n - out.size()));
                }
            }
            return out;
        }

        /** Time first; at the same time the source rank (reversed when ascending, so ascending is the exact mirror). */
        static Comparator<Row> order(boolean asc) {
            return asc
                    ? Comparator.comparing(Row::at).thenComparing(Row::src, Comparator.reverseOrder())
                    : Comparator.comparing(Row::at, Comparator.reverseOrder()).thenComparing(Row::src);
        }
    }

    record Paged(List<ManageDtos.Item> items, ActivityCursor.Position next, int scanned) {}

    /**
     * Reads rows after {@code start} until {@code limit + 1} map to an item, the sources are exhausted, or the scan budget is spent.
     * {@code mapper} returns a list aligned with its input; null = drop the row.
     */
    static Paged scan(Instant from, Instant to, ActivityCursor.Position start, boolean asc, int limit, Merged src,
                      Function<List<Row>, List<ManageDtos.Item>> mapper) {
        List<ManageDtos.Item> items = new ArrayList<>(limit);
        Set<String> seen = new HashSet<>();
        ActivityCursor.Position pos = start, lastItem = null;
        int scanned = 0;
        int chunk = limit + 1;
        while (true) {
            List<Row> rows = src.after(pos, from, to, asc, chunk);
            List<ManageDtos.Item> mapped = rows.isEmpty() ? List.of() : mapper.apply(rows);
            for (int i = 0; i < rows.size(); i++) {
                ActivityCursor.Position p = rows.get(i).position();
                ManageDtos.Item it = i < mapped.size() ? mapped.get(i) : null;
                if (it != null && seen.add(it.key())) {
                    if (items.size() == limit) return new Paged(items, lastItem, scanned);   // the (limit+1)th: more exist
                    items.add(it);
                    lastItem = p;
                }
                pos = p;
                scanned++;
            }
            if (rows.size() < chunk) return new Paged(items, null, scanned);                 // exhausted
            if (scanned >= SCAN_BUDGET) return new Paged(items, pos, scanned);               // bounded: continue later
            chunk = Math.min(chunk * 2, MAX_CHUNK);
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    //  GET /manage/{posts|comments|likes}
    // ══════════════════════════════════════════════════════════════════════

    public ManageDtos.Page list(UUID userId, ActivityCategory tab, ListRequest r) {
        if (!tab.isManage()) throw ActivityErrors.notFound();
        long started = System.nanoTime();
        int limit = limit(r.limit());
        int sort = ActivityQueryService.parseSortMode(r.sort());
        if (sort == ActivityCursor.SORT_RELEVANT) throw ActivityErrors.invalidRange("sort must be desc or asc.");
        boolean asc = sort == ActivityCursor.SORT_ASC;
        String type = ActivityQueryService.parseType(tab, r.type());
        Instant from = ActivityQueryService.parseInstant(r.from(), "from", false);
        Instant to = ActivityQueryService.parseInstant(r.to(), "to", true);
        if (from != null && to != null && !from.isBefore(to)) throw ActivityErrors.invalidRange("from must be before to.");
        ActivityCursor.Filters filters = new ActivityCursor.Filters(tab, type, from, to, sort);
        ActivityCursor.Position start = cursors.decode(userId, filters, r.cursor());
        Instant lo = from == null ? ActivityQueryService.MIN_TIME : from;
        Instant hi = to == null ? ActivityQueryService.MAX_TIME : to;

        Paged page = switch (tab) {
            case MY_POSTS -> scan(lo, hi, start, asc, limit, postSources(userId, type), rows -> mapPosts(userId, type, rows));
            case MY_COMMENTS -> scan(lo, hi, start, asc, limit, commentSources(userId, type), rows -> mapComments(userId, rows));
            case MY_LIKES -> scan(lo, hi, start, asc, limit, likeSources(userId, type), rows -> mapLikes(userId, type, rows));
            default -> throw ActivityErrors.notFound();
        };
        String next = page.next() == null ? null : cursors.encode(userId, filters, page.next());
        log.debug("[ACTIVITY-MANAGE] list {} items={} scanned={} more={} in {} ms", tab.key(), page.items().size(), page.scanned(),
                next != null, (System.nanoTime() - started) / 1_000_000);
        return new ManageDtos.Page(page.items(), next, ActivityHttp.iso(Instant.now()));
    }

    static int limit(Integer limit) {
        if (limit == null) return LIMIT;
        return Math.max(1, Math.min(LIMIT, limit));
    }

    // ── sources ──────────────────────────────────────────────────────────

    private Merged postSources(UUID me, String type) {
        Merged m = new Merged();
        if (!"story".equals(type)) m.add(0, myPostsPart(me, "reel".equals(type)));
        if (type == null || "story".equals(type)) m.add(1, storiesPart(me));
        return m;
    }

    private Part myPostsPart(UUID me, boolean reelsOnly) {
        return new Part() {
            public List<Row> page(Instant f, Instant t, boolean asc, int n) {
                List<PostByAuthorEntity> r = reelsOnly
                        ? (asc ? postPages.reelsPageAsc(me, f, t, n) : postPages.reelsPageDesc(me, f, t, n))
                        : (asc ? postPages.pageAsc(me, f, t, n) : postPages.pageDesc(me, f, t, n));
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getPostId(), x)).toList();
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                List<PostByAuthorEntity> r = reelsOnly
                        ? (asc ? postPages.reelsTiesAsc(me, at, tie, n) : postPages.reelsTiesDesc(me, at, tie, n))
                        : (asc ? postPages.tiesAsc(me, at, tie, n) : postPages.tiesDesc(me, at, tie, n));
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getPostId(), x)).toList();
            }
        };
    }

    /** Stories live in a tiny partition (a day, then gone): read it once, order and filter it in memory. */
    private Part storiesPart(UUID me) {
        return new Part() {
            private List<StoryByAuthorEntity> live;
            private List<StoryByAuthorEntity> live() {
                if (live == null) live = liveStories(me);
                return live;
            }
            private List<Row> rows(java.util.function.Predicate<StoryByAuthorEntity> keep, boolean asc, int n) {
                Comparator<StoryByAuthorEntity> desc = Comparator.comparing(StoryByAuthorEntity::getCreatedAt, Comparator.reverseOrder())
                        .thenComparing(s -> s.getStoryId().toString());
                List<StoryByAuthorEntity> r = new ArrayList<>(live().stream().filter(keep).toList());
                r.sort(asc ? desc.reversed() : desc);
                return r.stream().limit(n).map(s -> new Row(1, s.getCreatedAt(), s.getStoryId(), s)).toList();
            }
            public List<Row> page(Instant f, Instant t, boolean asc, int n) {
                return rows(s -> !s.getCreatedAt().isBefore(f) && s.getCreatedAt().isBefore(t), asc, n);
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                String id = tie.toString();
                return rows(s -> s.getCreatedAt().equals(at)
                        && (asc ? s.getStoryId().toString().compareTo(id) < 0 : s.getStoryId().toString().compareTo(id) > 0), asc, n);
            }
        };
    }

    List<StoryByAuthorEntity> liveStories(UUID me) {
        Instant now = Instant.now();
        List<StoryByAuthorEntity> out = new ArrayList<>();
        for (StoryByAuthorEntity s : stories.activeStories(me)) {
            if (s.getStoryId() == null || s.getCreatedAt() == null) continue;
            if (s.getExpiresAt() != null && !s.getExpiresAt().isAfter(now)) continue;
            out.add(s);
        }
        return out;
    }

    private Merged commentSources(UUID me, String type) {
        Boolean reply = type == null ? null : "reply".equals(type);
        return new Merged().add(0, new Part() {
            public List<Row> page(Instant f, Instant t, boolean asc, int n) {
                List<CommentByAuthorEntity> r = reply == null
                        ? (asc ? commentPages.pageAsc(me, f, t, n) : commentPages.pageDesc(me, f, t, n))
                        : (asc ? commentPages.pageAscKind(me, reply, f, t, n) : commentPages.pageDescKind(me, reply, f, t, n));
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getCommentId(), x)).toList();
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                List<CommentByAuthorEntity> r = reply == null
                        ? (asc ? commentPages.tiesAsc(me, at, tie, n) : commentPages.tiesDesc(me, at, tie, n))
                        : (asc ? commentPages.tiesAscKind(me, reply, at, tie, n) : commentPages.tiesDescKind(me, reply, at, tie, n));
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getCommentId(), x)).toList();
            }
        });
    }

    private Merged likeSources(UUID me, String type) {
        Merged m = new Merged();
        if (!"comment".equals(type)) m.add(0, new Part() {
            public List<Row> page(Instant f, Instant t, boolean asc, int n) {
                List<ReactionByUserEntity> r = asc ? likePages.pageAsc(me, f, t, n) : likePages.pageDesc(me, f, t, n);
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getPostId(), x)).toList();
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                List<ReactionByUserEntity> r = asc ? likePages.tiesAsc(me, at, tie, n) : likePages.tiesDesc(me, at, tie, n);
                return r.stream().map(x -> new Row(0, x.getCreatedAt(), x.getPostId(), x)).toList();
            }
        });
        if (type == null || "comment".equals(type)) m.add(1, new Part() {
            public List<Row> page(Instant f, Instant t, boolean asc, int n) {
                List<CommentReactionByUserEntity> r = asc ? commentLikePages.pageAsc(me, f, t, n) : commentLikePages.pageDesc(me, f, t, n);
                return r.stream().map(x -> new Row(1, x.getCreatedAt(), x.getCommentId(), x)).toList();
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                List<CommentReactionByUserEntity> r = asc ? commentLikePages.tiesAsc(me, at, tie, n) : commentLikePages.tiesDesc(me, at, tie, n);
                return r.stream().map(x -> new Row(1, x.getCreatedAt(), x.getCommentId(), x)).toList();
            }
        });
        return m;
    }

    // ══════════════════════════════════════════════════════════════════════
    //  mappers
    // ══════════════════════════════════════════════════════════════════════

    // ── Posts tab: my posts, reels and stories (own content is always available) ─────────────────────

    List<ManageDtos.Item> mapPosts(UUID me, String type, List<Row> rows) {
        List<UUID> postIds = new ArrayList<>();
        for (Row r : rows) if (r.src() == 0) postIds.add(r.id());
        Map<UUID, PostByIdEntity> byId = loadPosts(postIds);

        // Media facts (aspect, length, count) come from the same hydration the lists use; only posts that have media need it.
        List<UUID> withMedia = new ArrayList<>();
        for (UUID id : postIds) {
            PostByIdEntity p = byId.get(id);
            if (p != null && servable(p) && p.getMediaUrls() != null && !p.getMediaUrls().isEmpty() && me.equals(p.getAuthorId())) withMedia.add(id);
        }
        Map<UUID, FeedItemResponse> hydrated = new HashMap<>();
        if (!withMedia.isEmpty()) {
            try {
                for (FeedItemResponse f : hydrator.hydrateByIds(withMedia)) if (f != null && f.id() != null) hydrated.put(f.id(), f);
            } catch (RuntimeException e) {
                log.warn("[ACTIVITY-MANAGE] media facts skipped for {} posts ({})", withMedia.size(), e.getClass().getSimpleName());
            }
        }

        List<ManageDtos.Item> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            if (r.src() == 1) { out.add(storyItem((StoryByAuthorEntity) r.e())); continue; }
            PostByIdEntity p = byId.get(r.id());
            if (p == null || !isLive(p) || !me.equals(p.getAuthorId())) { out.add(null); continue; }
            ManageDtos.Item it = postItem(p, r.at(), hydrated.get(p.getId()));
            boolean reel = "reel".equals(((ManageDtos.PostContent) it.json().get("content")).kind());
            if ("post".equals(type) && reel) { out.add(null); continue; }
            out.add(it);
        }
        return out;
    }

    private static boolean servable(PostByIdEntity p) {
        return p.getStatus() == null || "PUBLISHED".equalsIgnoreCase(p.getStatus());
    }

    /** A post still in the author's hands: not soft-deleted, not purged. (Held and removed ones are kept: the owner sees them.) */
    private static boolean isLive(PostByIdEntity p) {
        return !"DELETED".equalsIgnoreCase(p.getStatus());
    }

    static String reviewStateOfPost(String status) {
        if (status == null || status.isBlank()) return null;
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "PENDING_REVIEW" -> "under_review";
            case "REMOVED", "REJECTED" -> "removed";
            default -> null;
        };
    }

    static String audienceOf(String visibility) {
        return switch (PostAudience.of(visibility)) {
            case PUBLIC -> "public";
            case FOLLOWERS -> "followers";
            case ONLY_ME -> "only_me";
        };
    }

    ManageDtos.Item postItem(PostByIdEntity p, Instant at, FeedItemResponse f) {
        boolean reel = "REEL".equalsIgnoreCase(p.getPostType());
        String kind = reel ? "reel" : "post";
        List<PostMediaDto> media = f == null ? null : f.media();
        PostMediaDto first = media == null || media.isEmpty() ? null : media.get(0);
        boolean video = first != null && "VIDEO".equalsIgnoreCase(first.type());
        String thumb = first != null ? ActivityContentResolver.thumbOf(first, video, p) : entityThumb(p);
        int count = media != null ? media.size() : p.getMediaUrls() == null ? 0 : p.getMediaUrls().size();
        ManageDtos.PostContent content = new ManageDtos.PostContent(p.getId().toString(), kind,
                ActivityContentResolver.snippet(p.getTextContent(), CAPTION_MAX), thumb,
                first == null ? null : first.aspectRatio(), video ? first.durationMs() : null, count, null);
        String review = reviewStateOfPost(p.getStatus());
        boolean mine = review == null;
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("id", p.getId().toString());
        j.put("tab", "posts");
        j.put("kind", kind);
        j.put("at", ActivityHttp.iso(at));
        j.put("available", true);
        j.put("audience", audienceOf(p.getVisibility()));
        j.put("reviewState", review);
        j.put("editedAt", ActivityHttp.iso(p.getEditedAt()));
        j.put("canEdit", mine);
        j.put("canChangeAudience", mine);
        j.put("canDelete", mine);
        j.put("content", content);
        return new ManageDtos.Item(kind + ":" + p.getId(), j);
    }

    /** A still image from the stored row: the poster frame, or the first non-video media url. Never a video file. */
    private static String entityThumb(PostByIdEntity p) {
        if (p.getThumbnailUrl() != null) return p.getThumbnailUrl();
        List<String> urls = p.getMediaUrls(), types = p.getMediaTypes();
        if (urls == null) return null;
        for (int i = 0; i < urls.size(); i++) {
            String t = types != null && i < types.size() ? types.get(i) : null;
            if (urls.get(i) != null && !"VIDEO".equalsIgnoreCase(t)) return urls.get(i);
        }
        return null;
    }

    ManageDtos.Item storyItem(StoryByAuthorEntity s) {
        boolean video = "VIDEO".equalsIgnoreCase(s.getStoryType());
        String thumb = s.getThumbnailUrl() != null ? s.getThumbnailUrl() : (video ? null : s.getMediaUrl());
        ManageDtos.PostContent content = new ManageDtos.PostContent(s.getStoryId().toString(), "story",
                ActivityContentResolver.snippet(s.getTextContent(), CAPTION_MAX), thumb, null, null,
                s.getMediaUrl() == null ? 0 : 1, ActivityHttp.iso(s.getExpiresAt()));
        String review = reviewStateOfComment(s.getModerationStatus());
        Map<String, Object> j = new LinkedHashMap<>();
        j.put("id", s.getStoryId().toString());
        j.put("tab", "posts");
        j.put("kind", "story");
        j.put("at", ActivityHttp.iso(s.getCreatedAt()));
        j.put("available", true);
        j.put("audience", audienceOf(s.getVisibility()));
        j.put("reviewState", review);
        j.put("editedAt", null);
        j.put("canEdit", false);
        j.put("canChangeAudience", false);
        j.put("canDelete", true);
        j.put("content", content);
        return new ManageDtos.Item("story:" + s.getStoryId(), j);
    }

    private Map<UUID, PostByIdEntity> loadPosts(Collection<UUID> ids) {
        Map<UUID, PostByIdEntity> out = new HashMap<>();
        for (List<UUID> chunk : ActivityQueryService.chunks(new LinkedHashSet<>(ids))) {
            posts.findAllById(chunk).forEach(p -> out.put(p.getId(), p));
        }
        return out;
    }

    /** Moderation state of a comment or story: nothing for cleared or old rows, held rows are under review, rejected ones removed. */
    static String reviewStateOfComment(String moderationStatus) {
        if (moderationStatus == null || moderationStatus.isBlank()) return null;
        return switch (moderationStatus.toUpperCase(Locale.ROOT)) {
            case "APPROVED" -> null;
            case "REJECTED" -> "removed";
            default -> "under_review";
        };
    }

    // ── Comments tab: my comments and replies ────────────────────────────

    List<ManageDtos.Item> mapComments(UUID me, List<Row> rows) {
        Set<UUID> ids = new LinkedHashSet<>();
        for (Row r : rows) ids.add(r.id());
        Map<UUID, CommentLookupEntity> lookups = loadLookups(ids);

        // The live row gives the current text and tells a reply that a deleted parent took with it (its lookup row stays behind).
        Map<UUID, String> text = new HashMap<>();
        Map<UUID, UUID> postOf = new HashMap<>();
        Set<UUID> postIds = new LinkedHashSet<>();
        List<CommentByAuthorEntity> dead = new ArrayList<>();
        for (Row r : rows) {
            CommentByAuthorEntity a = (CommentByAuthorEntity) r.e();
            CommentLookupEntity l = lookups.get(r.id());
            if (l == null) { dead.add(a); continue; }                      // the comment is gone (deleted, or its post was purged)
            if (!me.equals(l.getAuthorId())) continue;                     // never a row of somebody else
            String t = liveText(l);
            if (t == null) { dead.add(a); continue; }
            text.put(r.id(), t);
            if (l.getPostId() != null) { postOf.put(r.id(), l.getPostId()); postIds.add(l.getPostId()); }
        }
        repairDead(me, dead);
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(me, postIds);

        List<ManageDtos.Item> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            String t = text.get(r.id());
            if (t == null) { out.add(null); continue; }
            CommentLookupEntity l = lookups.get(r.id());
            boolean reply = Boolean.TRUE.equals(l.getReply());
            String kind = reply ? "reply" : "comment";
            String body = Objects.requireNonNullElse(ActivityContentResolver.snippet(t, COMMENT_TEXT_MAX), "");
            ActivityContentResolver.Resolved res = postOf.get(r.id()) == null ? null : resolved.get(postOf.get(r.id()));
            Map<String, Object> j = new LinkedHashMap<>();
            j.put("id", r.id().toString());
            j.put("tab", "comments");
            j.put("kind", kind);
            j.put("at", ActivityHttp.iso(r.at()));
            if (res == null || !res.available()) {
                j.put("available", false);
                j.put("comment", new ManageDtos.OwnCommentBody(r.id().toString(), body));
            } else {
                j.put("available", true);
                j.put("editedAt", ActivityHttp.iso(l.getEditedAt()));
                j.put("reviewState", reviewStateOfComment(l.getModerationStatus()));
                j.put("comment", new ManageDtos.CommentBody(r.id().toString(), body, l.getPostId().toString(),
                        l.getParentId() == null ? null : l.getParentId().toString()));
                j.put("content", res.content());
            }
            out.add(new ManageDtos.Item(kind + ":" + r.id(), j));
        }
        return out;
    }

    private Map<UUID, CommentLookupEntity> loadLookups(Collection<UUID> ids) {
        Map<UUID, CommentLookupEntity> out = new HashMap<>();
        for (List<UUID> chunk : ActivityQueryService.chunks(ids)) {
            commentLookups.findAllById(chunk).forEach(l -> out.put(l.getCommentId(), l));
        }
        return out;
    }

    /** Rows whose comment no longer exists are removed from the index, so it repairs itself (best effort, never fails a read). */
    private void repairDead(UUID me, List<CommentByAuthorEntity> dead) {
        for (CommentByAuthorEntity a : dead) {
            try { commentPages.deleteRow(me, a.getCreatedAt(), a.getCommentId()); }
            catch (RuntimeException e) { log.debug("[ACTIVITY-MANAGE] repair skipped ({})", e.getClass().getSimpleName()); }
        }
        if (!dead.isEmpty()) log.debug("[ACTIVITY-MANAGE] repaired {} dead comment rows", dead.size());
    }

    /** The comment's current text, "" for a media-only comment, or null when the comment no longer exists. */
    String liveText(CommentLookupEntity l) {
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

    /**
     * The text of a comment I LIKED (somebody else's, usually) as the thread read would show it to me: nothing when the comment is
     * held, rejected or limited by moderation (those are visible to their author only), or gone. Null means "show it as unavailable".
     */
    String liveTextVisibleTo(UUID viewer, CommentLookupEntity l) {
        boolean mine = viewer.equals(l.getAuthorId());
        if (Boolean.TRUE.equals(l.getReply())) {
            if (l.getParentId() == null) return null;
            return replies.findRow(l.getParentId(), l.getCreatedAt(), l.getCommentId())
                    .filter(x -> !Boolean.TRUE.equals(x.getDeleted()))
                    .filter(x -> mine || shownToOthers(x.getModerationStatus(), x.getLimited()))
                    .map(ReplyByCommentEntity::getTextContent).map(t -> t == null ? "" : t).orElse(null);
        }
        if (l.getPostId() == null) return null;
        return comments.findRow(l.getPostId(), l.getCreatedAt(), l.getCommentId())
                .filter(x -> !Boolean.TRUE.equals(x.getDeleted()))
                .filter(x -> mine || shownToOthers(x.getModerationStatus(), x.getLimited()))
                .map(CommentByPostEntity::getTextContent).map(t -> t == null ? "" : t).orElse(null);
    }

    /** Same convention as the thread read: no status or APPROVED reads as cleared; held, rejected and limited are for the author only. */
    static boolean shownToOthers(String moderationStatus, Boolean limited) {
        if (Boolean.TRUE.equals(limited)) return false;
        return moderationStatus == null || moderationStatus.isBlank() || "APPROVED".equalsIgnoreCase(moderationStatus);
    }

    // ── Likes tab: posts, reels and comments I liked ─────────────────────

    List<ManageDtos.Item> mapLikes(UUID me, String type, List<Row> rows) {
        List<UUID> postLikeIds = new ArrayList<>();
        List<UUID> commentLikeIds = new ArrayList<>();
        for (Row r : rows) (r.src() == 0 ? postLikeIds : commentLikeIds).add(r.id());
        Map<UUID, CommentLookupEntity> lookups = commentLikeIds.isEmpty() ? Map.of() : loadLookups(commentLikeIds);
        Map<UUID, String> commentText = new HashMap<>();
        Set<UUID> parentPosts = new LinkedHashSet<>(postLikeIds);
        for (UUID cid : commentLikeIds) {
            CommentLookupEntity l = lookups.get(cid);
            if (l == null || l.getPostId() == null) continue;
            String t = liveTextVisibleTo(me, l);
            if (t == null) continue;
            commentText.put(cid, t);
            parentPosts.add(l.getPostId());
        }
        Map<UUID, ActivityContentResolver.Resolved> resolved = resolver.resolve(me, parentPosts);

        List<ManageDtos.Item> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            Map<String, Object> j = new LinkedHashMap<>();
            if (r.src() == 0) {
                ActivityContentResolver.Resolved res = resolved.get(r.id());
                if (type != null && (res == null || !type.equals(res.kind()))) { out.add(null); continue; }
                j.put("id", r.id().toString());
                j.put("tab", "likes");
                if (res == null || !res.available()) {
                    j.put("kind", "post");
                    j.put("at", ActivityHttp.iso(r.at()));
                    j.put("available", false);
                    out.add(new ManageDtos.Item("post:" + r.id(), j));
                } else {
                    j.put("kind", res.kind());
                    j.put("at", ActivityHttp.iso(r.at()));
                    j.put("available", true);
                    j.put("content", res.content());
                    j.put("comment", null);
                    out.add(new ManageDtos.Item("post:" + r.id(), j));
                }
            } else {
                CommentReactionByUserEntity c = (CommentReactionByUserEntity) r.e();
                CommentLookupEntity l = lookups.get(r.id());
                String t = commentText.get(r.id());
                ActivityContentResolver.Resolved res = l == null || l.getPostId() == null ? null : resolved.get(l.getPostId());
                j.put("id", r.id().toString());
                j.put("tab", "likes");
                j.put("kind", "comment");
                j.put("at", ActivityHttp.iso(r.at()));
                if (t == null || res == null || !res.available()) {
                    j.put("available", false);
                } else {
                    j.put("available", true);
                    j.put("content", res.content());
                    j.put("comment", new ManageDtos.LikedCommentBody(r.id().toString(),
                            Objects.requireNonNullElse(ActivityContentResolver.snippet(t, LIKED_COMMENT_TEXT_MAX), ""),
                            l.getPostId().toString()));
                }
                out.add(new ManageDtos.Item("comment:" + r.id(), j));
            }
        }
        return out;
    }

    // ══════════════════════════════════════════════════════════════════════
    //  GET /manage/summary
    // ══════════════════════════════════════════════════════════════════════

    public ManageDtos.Summary summary(UUID userId) {
        Map<String, Long> counts = redisState.cachedManageCounts(userId).orElseGet(() -> computeCounts(userId));
        return new ManageDtos.Summary(counts, COUNT_CAP, ActivityHttp.iso(Instant.now()));
    }

    Map<String, Long> computeCounts(UUID me) {
        long started = System.nanoTime();
        Map<String, Long> out = new LinkedHashMap<>();
        boolean complete = true;
        complete &= count(out, "posts", () -> countPosts(me));
        complete &= count(out, "comments", () -> countComments(me));
        complete &= count(out, "likes", () -> countLikes(me));
        if (complete) redisState.cacheManageCounts(me, out);
        log.debug("[ACTIVITY-MANAGE] counts complete={} in {} ms", complete, (System.nanoTime() - started) / 1_000_000);
        return out;
    }

    private static boolean count(Map<String, Long> out, String key, java.util.function.LongSupplier n) {
        try {
            out.put(key, Math.min(COUNT_CAP, n.getAsLong()));
            return true;
        } catch (RuntimeException e) {
            log.warn("[ACTIVITY-MANAGE] count {} failed ({})", key, e.getClass().getSimpleName());
            out.put(key, 0L);
            return false;
        }
    }

    /** My posts and reels in {@code posts_by_author} (a delete removes its row) plus my live stories. Ids only, capped. */
    long countPosts(UUID me) {
        long n = postPages.newestIds(me, COUNT_CAP + 1).size();
        if (n > COUNT_CAP) return n;
        return n + liveStories(me).size();
    }

    /** Comments and replies that still exist and whose post I can still see. */
    long countComments(UUID me) {
        List<CommentByAuthorEntity> rows = commentPages.newest(me, COUNT_CAP + 1);
        if (rows.isEmpty()) return 0;
        Set<UUID> ids = new LinkedHashSet<>();
        for (CommentByAuthorEntity r : rows) ids.add(r.getCommentId());
        Map<UUID, CommentLookupEntity> lookups = loadLookups(ids);
        Set<UUID> postIds = new LinkedHashSet<>();
        for (CommentLookupEntity l : lookups.values()) if (me.equals(l.getAuthorId()) && l.getPostId() != null) postIds.add(l.getPostId());
        Set<UUID> available = resolver.availableIds(me, postIds);
        long n = 0;
        for (CommentByAuthorEntity r : rows) {
            CommentLookupEntity l = lookups.get(r.getCommentId());
            if (l != null && me.equals(l.getAuthorId()) && l.getPostId() != null && available.contains(l.getPostId())) n++;
        }
        return n;
    }

    /** Post and reel likes of posts I can still see, plus likes of comments that still exist on such posts. */
    long countLikes(UUID me) {
        long n = 0;
        List<ReactionByUserEntity> postLikes = likePages.newest(me, COUNT_CAP + 1);
        if (!postLikes.isEmpty()) {
            Set<UUID> ids = new LinkedHashSet<>();
            for (ReactionByUserEntity r : postLikes) ids.add(r.getPostId());
            Set<UUID> available = resolver.availableIds(me, ids);
            for (ReactionByUserEntity r : postLikes) if (available.contains(r.getPostId())) n++;
        }
        List<CommentReactionByUserEntity> commentLikes = commentLikePages.newest(me, COUNT_CAP + 1);
        if (!commentLikes.isEmpty()) {
            Set<UUID> ids = new LinkedHashSet<>();
            for (CommentReactionByUserEntity r : commentLikes) ids.add(r.getCommentId());
            Map<UUID, CommentLookupEntity> lookups = loadLookups(ids);
            Set<UUID> postIds = new LinkedHashSet<>();
            for (CommentLookupEntity l : lookups.values()) if (l.getPostId() != null) postIds.add(l.getPostId());
            Set<UUID> available = resolver.availableIds(me, postIds);
            for (CommentReactionByUserEntity r : commentLikes) {
                CommentLookupEntity l = lookups.get(r.getCommentId());
                if (l != null && l.getPostId() != null && available.contains(l.getPostId())) n++;
            }
        }
        return n;
    }
}
