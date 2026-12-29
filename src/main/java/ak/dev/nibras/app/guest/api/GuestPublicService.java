package ak.dev.nibras.app.guest.api;

import ak.dev.nibras.app.guest.api.GuestDtos.*;
import ak.dev.nibras.app.guest.api.GuestQueries.*;
import ak.dev.nibras.app.guest.config.GuestProperties;
import ak.dev.nibras.app.guest.project.GuestProjector;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.search.text.TextNormalizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * What the public (guest) endpoints answer. Reads PostgreSQL ONLY through {@link GuestQueries} (the guest_* views as guest_reader).
 * Documented exceptions (docs/guest/DESIGN.md C and D): comments are read from Cassandra after the post is proven visible, and a post
 * that is not projected yet is projected on demand by {@link GuestProjector}.
 */
@Slf4j
@Service
public class GuestPublicService {

    public static final int MAX_REELS = 10;
    public static final int MAX_OTHER = 20;
    public static final Set<String> LANGUAGES = Set.of("ckb", "ar", "kmr", "en", "all");

    private static final int PER_AUTHOR = 2;
    private static final Pattern TAG_OK = Pattern.compile("^[\\p{L}\\p{M}\\p{N}_]{1,50}$");
    private static final String NEG_PREFIX = "guest:neg:";

    private final GuestQueries q;
    private final GuestProperties props;
    private final GuestProjector projector;
    private final CommentByPostRepository comments;
    private final StringRedisTemplate redis;
    /** A burst of unknown ids cannot turn into a burst of Cassandra reads. */
    private final Semaphore projections = new Semaphore(6);

    public GuestPublicService(GuestQueries q, GuestProperties props, GuestProjector projector, CommentByPostRepository comments, StringRedisTemplate redis) {
        this.q = q; this.props = props; this.projector = projector; this.comments = comments; this.redis = redis;
    }

    /** A request the caller got wrong (bad cursor, short search, unknown language): 400. */
    public static final class BadRequest extends RuntimeException {
        public BadRequest() { super("bad request", null, false, false); }
    }

    // ───────────── reels and popular posts ─────────────

    public Page<PostCard> reels(String langParam, String cursor, Integer limitParam) {
        int limit = limit(limitParam, MAX_REELS);
        String lang = lang(langParam);
        String phase;
        long rank = -1;
        UUID id = GuestQueries.MIN_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "r", "wwlu");
            if (langParam != null && !langParam.isBlank() && !c.get(0).equals(lang)) throw new GuestCursor.BadCursor();
            lang = c.get(0);
            if (!LANGUAGES.contains(lang) || !(c.get(1).equals("l") || c.get(1).equals("a"))) throw new GuestCursor.BadCursor();
            phase = c.get(1);
            rank = Long.parseLong(c.get(2));
            id = UUID.fromString(c.get(3));
        } else {
            phase = lang.equals("all") ? "a" : "l";
        }
        List<Candidate> take = new ArrayList<>();
        Map<UUID, Integer> perAuthor = new HashMap<>();
        boolean exhausted = false;
        for (int round = 0; round < 8 && take.size() < limit; round++) {
            int want = limit * 4;
            List<Candidate> batch = phase.equals("l") ? q.reelRank(lang, rank, id, want)
                    : lang.equals("all") ? q.reelRank("all", rank, id, want) : q.reelRankAllExcluding(lang, rank, id, want);
            if (batch.isEmpty()) {
                if (phase.equals("l")) { phase = "a"; rank = -1; id = GuestQueries.MIN_UUID; continue; }
                exhausted = true;
                break;
            }
            for (Candidate c : batch) {
                rank = c.rank();
                id = c.postId();
                if (perAuthor.merge(c.authorId(), 1, Integer::sum) > PER_AUTHOR) continue;     // at most 2 per author per page
                take.add(c);
                if (take.size() == limit) break;
            }
        }
        List<PostCard> items = cards(take.stream().map(Candidate::postId).toList(), true);
        String next = exhausted || take.isEmpty() ? null : GuestCursor.encode("r", lang, phase, rank, id);
        return new Page<>(items, next);
    }

    public Page<PostCard> posts(String langParam, String cursor, Integer limitParam) {
        int limit = limit(limitParam, MAX_OTHER);
        String lang = lang(langParam);
        String phase;
        long pop = Long.MAX_VALUE;
        Instant at = GuestQueries.FAR_FUTURE;
        UUID id = GuestQueries.MAX_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "p", "wwltu");
            if (langParam != null && !langParam.isBlank() && !c.get(0).equals(lang)) throw new GuestCursor.BadCursor();
            lang = c.get(0);
            if (!LANGUAGES.contains(lang) || !(c.get(1).equals("l") || c.get(1).equals("a"))) throw new GuestCursor.BadCursor();
            phase = c.get(1);
            pop = Long.parseLong(c.get(2));
            at = GuestCursor.parseInstant(c.get(3));
            id = UUID.fromString(c.get(4));
        } else {
            phase = lang.equals("all") ? "a" : "l";
        }
        List<PopRow> take = new ArrayList<>();
        boolean exhausted = false;
        for (int round = 0; round < 3 && take.size() < limit; round++) {
            String mode = lang.equals("all") ? "ANY" : phase.equals("l") ? "LANG" : "REST";
            List<PopRow> batch = q.popularPosts(mode, lang, pop, at, id, limit - take.size());
            for (PopRow r : batch) { take.add(r); pop = r.pop(); at = r.at(); id = r.id(); }
            if (take.size() >= limit) break;
            if (phase.equals("l") && !lang.equals("all")) { phase = "a"; pop = Long.MAX_VALUE; at = GuestQueries.FAR_FUTURE; id = GuestQueries.MAX_UUID; continue; }
            exhausted = true;
            break;
        }
        List<PostCard> items = cards(take.stream().map(PopRow::id).toList(), false);
        String next = exhausted || take.isEmpty() ? null : GuestCursor.encode("p", lang, phase, pop, at, id);
        return new Page<>(items, next);
    }

    // ───────────── one post ─────────────

    /** A post or reel by id; hidden, missing and malformed are the same {@link GuestNotFoundException}. */
    public PostCard post(String rawId) {
        UUID id = parseId(rawId);
        List<PostCard> c = cards(List.of(id), false);
        if (c.isEmpty() && projectOnDemand(id)) c = cards(List.of(id), false);
        if (c.isEmpty()) throw new GuestNotFoundException();
        return c.get(0);
    }

    /** The author of a visible post (for the Surrogate-Key), without a second round trip when the card is at hand. */
    public UUID authorOf(PostCard card) { return UUID.fromString(card.author().id()); }

    /** Projects a post that has no projection row yet. Returns true when the post is now visible to guests. */
    private boolean projectOnDemand(UUID id) {
        try {
            if (redis.hasKey(NEG_PREFIX + id)) return false;
        } catch (Exception ignored) { /* no negative cache */ }
        boolean got = false;
        try {
            got = projections.tryAcquire(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!got) return false;
        try {
            GuestProjector.Result r = projector.project(id);
            if (r != GuestProjector.Result.VISIBLE) {
                try { redis.opsForValue().set(NEG_PREFIX + id, "1", Duration.ofSeconds(60)); } catch (Exception ignored) { /* best effort */ }
            }
            return r == GuestProjector.Result.VISIBLE;
        } finally {
            projections.release();
        }
    }

    // ───────────── comments (Cassandra, after the post is proven visible) ─────────────

    public Page<Comment> comments(String rawId, String cursor, Integer limitParam) {
        UUID postId = parseId(rawId);
        int limit = limit(limitParam, MAX_OTHER);
        if (q.posts(List.of(postId)).isEmpty() && !(projectOnDemand(postId) && !q.posts(List.of(postId)).isEmpty())) throw new GuestNotFoundException();
        Instant at = Instant.EPOCH;
        UUID cid = GuestQueries.MIN_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "c", "tu");
            at = GuestCursor.parseInstant(c.get(0));
            cid = UUID.fromString(c.get(1));
        }
        List<Comment> out = new ArrayList<>();
        boolean exhausted = false;
        for (int round = 0; round < 4 && out.size() < limit; round++) {
            List<CommentByPostEntity> rows = comments.afterKey(postId, at, cid, limit * 2);
            if (rows.isEmpty()) { exhausted = true; break; }
            Set<UUID> authorIds = new HashSet<>();
            for (CommentByPostEntity r : rows) if (r.getAuthorId() != null) authorIds.add(r.getAuthorId());
            Map<UUID, AuthorRow> authors = q.authors(authorIds);
            for (CommentByPostEntity r : rows) {
                at = r.getCreatedAt();
                cid = r.getCommentId();
                if (out.size() >= limit) break;
                AuthorRow a = r.getAuthorId() == null ? null : authors.get(r.getAuthorId());
                if (a == null) continue;                                              // author not public: the comment is left out
                if (Boolean.TRUE.equals(r.getDeleted()) || r.getDeleted() == null) continue;   // fail closed on an unknown flag
                String m = r.getModerationStatus();
                if (m != null && !m.isBlank() && !"APPROVED".equalsIgnoreCase(m)) continue;
                if (Boolean.TRUE.equals(r.getLimited())) continue;                // text moderation v2: a limited comment is hidden from guests
                String body = GuestText.body(r.getTextContent(), 2000);
                if (body == null || body.isBlank()) continue;
                out.add(new Comment(r.getCommentId().toString(), body, iso(r.getCreatedAt()), authorCard(a)));
            }
            if (rows.size() < limit * 2 && out.size() < limit) { exhausted = true; break; }
        }
        String next = exhausted || out.isEmpty() ? null : GuestCursor.encode("c", at, cid);
        return new Page<>(out, next);
    }

    // ───────────── people ─────────────

    public ProfileCard profile(String rawName) {
        ProfileRow p = profileRow(rawName);
        long postsCount = q.visiblePostsCount(p.id());
        Map<String, Object> row = new HashMap<>();
        row.put("suspended", false);          // guest_users already excludes every account that fails an owner rule
        row.put("deleted", false);
        row.put("isPrivate", false);
        row.put("guestVisible", true);
        row.put("ageGroup", "adult");
        row.put("flagged", false);
        row.put("searchIndexable", true);
        row.put("id", p.id().toString());
        row.put("username", p.username());
        row.put("displayName", p.displayName());
        row.put("avatarUrl", GuestUrls.publicUrl(p.avatarUrl(), props.mediaBaseUrl()));
        row.put("bio", p.bio() == null ? "" : p.bio());
        row.put("verified", p.verified());
        row.put("followersCount", p.followers());
        row.put("followingCount", p.following());
        row.put("postsCount", postsCount);
        GuestRules.Result<GuestRules.PublicProfile> r = GuestRules.toPublicProfile(row);
        if (!r.ok()) throw new GuestNotFoundException();
        GuestRules.PublicProfile pp = r.value();
        if (pp.avatarUrl() == null && GuestUrls.isProxyPath(p.avatarUrl())) {
            // the rule keeps only https avatars; a relative proxy path is the app's own file and is safe: keep it for the web/app to prefix
            pp = new GuestRules.PublicProfile(pp.id(), pp.username(), pp.displayName(), p.avatarUrl(), pp.bio(), pp.verified(), pp.followersCount(), pp.followingCount(), pp.postsCount());
        }
        return new ProfileCard(pp.id(), pp.username(), pp.displayName(), pp.avatarUrl(), pp.bio(), pp.verified(), pp.followersCount(), pp.followingCount(),
                pp.postsCount(), p.indexable());
    }

    public UUID profileId(String rawName) { return profileRow(rawName).id(); }

    private ProfileRow profileRow(String rawName) {
        String name = rawName == null ? "" : rawName.strip();
        if (name.startsWith("@")) name = name.substring(1);
        name = name.toLowerCase(Locale.ROOT);
        if (!GuestRules.isGuestUsername(name)) throw new GuestNotFoundException();
        ProfileRow p = q.profile(name);
        if (p == null) throw new GuestNotFoundException();
        return p;
    }

    public Page<PostCard> profilePosts(String rawName, String cursor, Integer limitParam) {
        int limit = limit(limitParam, MAX_OTHER);
        UUID author = profileRow(rawName).id();
        Instant at = GuestQueries.FAR_FUTURE;
        UUID id = GuestQueries.MAX_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "u", "tu");
            at = GuestCursor.parseInstant(c.get(0));
            id = UUID.fromString(c.get(1));
        }
        List<Keyed> rows = q.profilePosts(author, at, id, limit);
        return keyedPage(rows, limit, "u");
    }

    public Page<PersonItem> popular(String cursor, Integer limitParam) {
        int limit = limit(limitParam, MAX_OTHER);
        long rank = Long.MAX_VALUE;
        long live = Long.MAX_VALUE;
        UUID id = GuestQueries.MAX_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "pp", "llu");
            rank = Long.parseLong(c.get(0));
            live = Long.parseLong(c.get(1));
            id = UUID.fromString(c.get(2));
        }
        List<PersonRow> rows = q.popularPeople(rank, live, id, limit);
        String next = null;
        if (rows.size() == limit) {
            PersonRow last = rows.get(rows.size() - 1);
            Long rf = q.rankFollowers(List.of(last.id())).get(last.id());
            if (rf != null) next = GuestCursor.encode("pp", rf, last.followers(), last.id());
        }
        return new Page<>(rows.stream().map(this::person).toList(), next);
    }

    public Items<PersonItem> searchUsers(String rawQ, Integer limitParam) {
        String text = searchText(rawQ);
        int limit = limit(limitParam, MAX_OTHER);
        String strict = TextNormalizer.strict(text);
        List<PersonRow> rows = q.searchPeople(text.toLowerCase(Locale.ROOT), strict == null ? "" : strict, limit);
        return new Items<>(rows.stream().map(this::person).toList());
    }

    // ───────────── tags ─────────────

    public Page<TagCount> searchTags(String rawQ, Integer limitParam) {
        String text = searchText(rawQ);
        String key = tagKey(text.replace(' ', '_'));
        if (key == null) return new Page<>(List.of(), null);
        return new Page<>(q.searchTags(key, limit(limitParam, MAX_OTHER)).stream().map(t -> new TagCount(t.key(), t.displayName(), t.posts())).toList(), null);
    }

    public Page<TagCount> trendingTags(Integer limitParam) {
        return new Page<>(q.trendingTags(7, limit(limitParam, MAX_OTHER)).stream().map(t -> new TagCount(t.key(), t.displayName(), t.posts())).toList(), null);
    }

    public record TagPage(String tag, String displayName, long postCount, List<PostCard> items, String next) { }

    public TagPage tag(String rawTag, String cursor, Integer limitParam) {
        int limit = limit(limitParam, MAX_OTHER);
        String key = tagKey(rawTag);
        if (key == null) throw new GuestNotFoundException();
        TagCountRow head = q.tagHeader(key);
        if (head == null) throw new GuestNotFoundException();                       // no visible post: the same 404
        Instant at = GuestQueries.FAR_FUTURE;
        UUID id = GuestQueries.MAX_UUID;
        if (cursor != null) {
            List<String> c = GuestCursor.decode(cursor, "t", "tu");
            at = GuestCursor.parseInstant(c.get(0));
            id = UUID.fromString(c.get(1));
        }
        Page<PostCard> page = keyedPage(q.tagPosts(key, at, id, limit), limit, "t");
        return new TagPage(head.key(), head.displayName(), head.posts(), page.items(), page.next());
    }

    // ───────────── helpers ─────────────

    private Page<PostCard> keyedPage(List<Keyed> rows, int limit, String tag) {
        List<PostCard> items = cards(rows.stream().map(Keyed::id).toList(), false);
        String next = null;
        if (rows.size() == limit && !rows.isEmpty()) {
            Keyed last = rows.get(rows.size() - 1);
            next = GuestCursor.encode(tag, last.at(), last.id());
        }
        return new Page<>(items, next);
    }

    /** Cards for ids, in the order given; an id that is no longer visible is simply left out. */
    List<PostCard> cards(List<UUID> ids, boolean firstMediaOnly) {
        if (ids.isEmpty()) return List.of();
        Map<UUID, PostRow> rows = q.posts(ids);
        if (rows.isEmpty()) return List.of();
        Set<UUID> authorIds = new HashSet<>();
        rows.values().forEach(r -> authorIds.add(r.authorId()));
        Map<UUID, AuthorRow> authors = q.authors(authorIds);
        Map<UUID, List<MediaRow>> media = q.media(rows.keySet());
        Map<UUID, List<TagRow>> tags = q.tags(rows.keySet());
        List<PostCard> out = new ArrayList<>();
        for (UUID id : ids) {
            PostRow r = rows.get(id);
            if (r == null) continue;
            AuthorRow a = authors.get(r.authorId());
            if (a == null) continue;
            List<MediaItem> m = new ArrayList<>();
            for (MediaRow x : media.getOrDefault(id, List.of())) {
                if (firstMediaOnly && !m.isEmpty()) break;
                String url = GuestUrls.publicUrl(x.url(), props.mediaBaseUrl());
                if (url == null) continue;
                m.add(new MediaItem(x.position(), x.kind(), url, x.width(), x.height(), x.durationMs(),
                        GuestUrls.publicUrl(x.thumbnailUrl(), props.mediaBaseUrl()), GuestUrls.publicUrl(x.hlsUrl(), props.mediaBaseUrl())));
            }
            List<TagItem> t = tags.getOrDefault(id, List.of()).stream().map(x -> new TagItem(x.key(), GuestText.line(x.displayName(), 80))).toList();
            out.add(new PostCard(id.toString(), r.kind().toLowerCase(Locale.ROOT), GuestText.body(r.caption(), 5000), r.language(), r.likeCount(), r.commentCount(),
                    iso(r.publishedAt()), r.indexable(), m, t, authorCard(a)));
        }
        return out;
    }

    private AuthorCard authorCard(AuthorRow a) {
        return new AuthorCard(a.id().toString(), a.username(), GuestText.line(a.displayName(), 80), GuestUrls.publicUrl(a.avatarUrl(), props.mediaBaseUrl()), a.verified());
    }

    private PersonItem person(PersonRow p) {
        return new PersonItem(p.id().toString(), p.username(), GuestText.line(p.displayName(), 80), GuestUrls.publicUrl(p.avatarUrl(), props.mediaBaseUrl()), p.verified(), p.followers());
    }

    static String iso(Instant t) {
        return t == null ? null : t.truncatedTo(ChronoUnit.MILLIS).toString();
    }

    static UUID parseId(String raw) {
        UUID u = GuestCursor.parseUuid(raw);
        if (u == null) throw new GuestNotFoundException();
        return u;
    }

    private static int limit(Integer l, int max) {
        if (l == null) return max;
        if (l < 1) throw new BadRequest();
        return Math.min(l, max);
    }

    private static String lang(String l) {
        if (l == null || l.isBlank()) return "all";
        String s = l.strip().toLowerCase(Locale.ROOT);
        if (!LANGUAGES.contains(s)) throw new BadRequest();
        return s;
    }

    private static String searchText(String raw) {
        if (raw == null) throw new BadRequest();
        String t = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        int n = t.codePointCount(0, t.length());
        if (n < 2 || n > 50) throw new BadRequest();
        return t;
    }

    /** The tag key a guest page uses: no '#', NFC, lower case, letters digits and underscore only; null when it cannot be a tag. */
    static String tagKey(String raw) {
        if (raw == null) return null;
        String t = Normalizer.normalize(raw.strip(), Normalizer.Form.NFC);
        if (t.startsWith("#")) t = t.substring(1);
        t = t.toLowerCase(Locale.ROOT);
        return TAG_OK.matcher(t).matches() ? t : null;
    }
}
