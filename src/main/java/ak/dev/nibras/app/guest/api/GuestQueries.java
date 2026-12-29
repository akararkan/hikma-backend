package ak.dev.nibras.app.guest.api;

import ak.dev.nibras.app.guest.config.GuestDatabase;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Every statement the public API runs, as the database role {@code guest_reader}: it reads the {@code guest_*} views and nothing else
 * (reference: docs/guest/code/queries.sql G1 to G14, mapped to the real views in docs/guest/SCHEMA.md). Named parameters only; a
 * hidden row and a missing row both return no row.
 */
@Repository
public class GuestQueries {

    private final NamedParameterJdbcTemplate jdbc;

    public GuestQueries(GuestDatabase db) {
        this.jdbc = db.jdbc();
    }

    public static final Instant FAR_FUTURE = Instant.parse("9999-12-31T00:00:00Z");
    public static final UUID MIN_UUID = new UUID(0, 0);
    public static final UUID MAX_UUID = new UUID(-1L, -1L);

    // ───────────── rows ─────────────

    public record Candidate(UUID postId, UUID authorId, long rank) { }

    public record PostRow(UUID id, UUID authorId, String kind, String caption, String language, long likeCount, long commentCount, Instant publishedAt, boolean indexable) { }

    public record AuthorRow(UUID id, String username, String displayName, String avatarUrl, boolean verified) { }

    public record MediaRow(UUID postId, int position, String kind, String url, Integer width, Integer height, Integer durationMs, String thumbnailUrl, String hlsUrl) { }

    public record TagRow(UUID postId, String key, String displayName) { }

    public record ProfileRow(UUID id, String username, String displayName, String avatarUrl, String bio, boolean verified, long followers, long following, boolean indexable) { }

    public record PersonRow(UUID id, String username, String displayName, String avatarUrl, boolean verified, long followers) { }

    public record TagCountRow(String key, String displayName, long posts) { }

    public record Keyed(UUID id, Instant at) { }

    public record PopularRow(UUID id, long rankFollowers) { }

    private static Instant inst(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    // ───────────── G1: reels (and the popular posts) ─────────────

    /** One language list of the reels order, after (rank, id). A hidden reel never appears: the view joins the live rules. */
    public List<Candidate> reelRank(String language, long afterRank, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT r.post_id, r.author_id, r.rank
                  FROM guest_reel_rank_v r
                 WHERE r.language = :language AND (r.rank, r.post_id) > (:rank, :id)
                 ORDER BY r.rank, r.post_id
                 LIMIT :limit
                """, new MapSqlParameterSource().addValue("language", language).addValue("rank", afterRank).addValue("id", afterId).addValue("limit", limit),
                (rs, i) -> new Candidate(rs.getObject("post_id", UUID.class), rs.getObject("author_id", UUID.class), rs.getLong("rank")));
    }

    /** The {@code all} list without the reels already served by the language list (no repeats across the two lists). */
    public List<Candidate> reelRankAllExcluding(String language, long afterRank, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT r.post_id, r.author_id, r.rank
                  FROM guest_reel_rank_v r
                 WHERE r.language = 'all' AND (r.rank, r.post_id) > (:rank, :id)
                   AND NOT EXISTS (SELECT 1 FROM guest_reel_rank_v l WHERE l.language = :language AND l.post_id = r.post_id)
                 ORDER BY r.rank, r.post_id
                 LIMIT :limit
                """, new MapSqlParameterSource().addValue("language", language).addValue("rank", afterRank).addValue("id", afterId).addValue("limit", limit),
                (rs, i) -> new Candidate(rs.getObject("post_id", UUID.class), rs.getObject("author_id", UUID.class), rs.getLong("rank")));
    }

    public record PopRow(UUID id, UUID authorId, long pop, Instant at) { }

    private static final String POP = "(p.like_count::bigint * 3 + p.comment_count::bigint * 2)";

    /** Popular posts of the last 30 days. {@code mode}: LANG = only this language, REST = every other language, ANY = no language filter. */
    public List<PopRow> popularPosts(String mode, String language, long afterPop, Instant afterAt, UUID afterId, int limit) {
        String cond = switch (mode) {
            case "LANG" -> " AND p.language = :language";
            case "REST" -> " AND p.language IS DISTINCT FROM :language";
            default -> "";
        };
        String sql = "SELECT p.id, p.author_id, " + POP + " AS pop, p.published_at FROM guest_posts p "
                + "WHERE p.kind = 'POST' AND p.published_at > now() - interval '30 days'" + cond
                + " AND (" + POP + ", p.published_at, p.id) < (:pop, :at, :id) ORDER BY " + POP + " DESC, p.published_at DESC, p.id DESC LIMIT :limit";
        MapSqlParameterSource ps = new MapSqlParameterSource().addValue("pop", afterPop).addValue("at", Timestamp.from(afterAt))
                .addValue("id", afterId).addValue("limit", limit);
        if (!"ANY".equals(mode)) ps.addValue("language", language);
        return jdbc.query(sql, ps, (rs, i) -> new PopRow(rs.getObject("id", UUID.class), rs.getObject("author_id", UUID.class), rs.getLong("pop"), inst(rs, "published_at")));
    }

    // ───────────── G2/G3: cards ─────────────

    public Map<UUID, PostRow> posts(Collection<UUID> ids) {
        Map<UUID, PostRow> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query("SELECT p.id, p.author_id, p.kind, p.caption, p.language, p.like_count, p.comment_count, p.published_at, p.indexable FROM guest_posts p WHERE p.id IN (:ids)",
                new MapSqlParameterSource("ids", ids), rs -> {
                    PostRow r = new PostRow(rs.getObject("id", UUID.class), rs.getObject("author_id", UUID.class), rs.getString("kind"), rs.getString("caption"),
                            rs.getString("language"), rs.getLong("like_count"), rs.getLong("comment_count"), inst(rs, "published_at"), rs.getBoolean("indexable"));
                    out.put(r.id(), r);
                });
        return out;
    }

    public Map<UUID, AuthorRow> authors(Collection<UUID> ids) {
        Map<UUID, AuthorRow> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query("SELECT u.id, u.username, u.display_name, u.avatar_url, u.verified FROM guest_users u WHERE u.id IN (:ids)",
                new MapSqlParameterSource("ids", ids), rs -> {
                    AuthorRow r = new AuthorRow(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("display_name"), rs.getString("avatar_url"), rs.getBoolean("verified"));
                    out.put(r.id(), r);
                });
        return out;
    }

    public Map<UUID, List<MediaRow>> media(Collection<UUID> postIds) {
        Map<UUID, List<MediaRow>> out = new LinkedHashMap<>();
        if (postIds.isEmpty()) return out;
        jdbc.query("SELECT m.post_id, m.position, m.kind, m.url, m.width, m.height, m.duration_ms, m.thumbnail_url, m.hls_url FROM guest_post_media m WHERE m.post_id IN (:ids) ORDER BY m.post_id, m.position",
                new MapSqlParameterSource("ids", postIds), rs -> {
                    MediaRow r = new MediaRow(rs.getObject("post_id", UUID.class), rs.getInt("position"), rs.getString("kind"), rs.getString("url"),
                            (Integer) rs.getObject("width"), (Integer) rs.getObject("height"), (Integer) rs.getObject("duration_ms"),
                            rs.getString("thumbnail_url"), rs.getString("hls_url"));
                    out.computeIfAbsent(r.postId(), k -> new ArrayList<>()).add(r);
                });
        return out;
    }

    public Map<UUID, List<TagRow>> tags(Collection<UUID> postIds) {
        Map<UUID, List<TagRow>> out = new LinkedHashMap<>();
        if (postIds.isEmpty()) return out;
        jdbc.query("SELECT t.post_id, t.canonical_key, t.display_name FROM guest_post_tags t WHERE t.post_id IN (:ids) ORDER BY t.post_id, t.position",
                new MapSqlParameterSource("ids", postIds), rs -> {
                    TagRow r = new TagRow(rs.getObject("post_id", UUID.class), rs.getString("canonical_key"), rs.getString("display_name"));
                    out.computeIfAbsent(r.postId(), k -> new ArrayList<>()).add(r);
                });
        return out;
    }

    // ───────────── G4/G5: profiles ─────────────

    public ProfileRow profile(String lowerUsername) {
        List<ProfileRow> r = jdbc.query("SELECT u.id, u.username, u.display_name, u.avatar_url, CASE WHEN COALESCE((SELECT pl.bio_limited FROM user_profiles pl WHERE pl.user_id = u.id), false) THEN '' ELSE u.bio END AS bio, u.verified, u.followers_count, u.following_count, u.search_indexable FROM guest_users u WHERE u.username = :u",
                new MapSqlParameterSource("u", lowerUsername), (rs, i) -> new ProfileRow(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("display_name"),
                        rs.getString("avatar_url"), rs.getString("bio"), rs.getBoolean("verified"), rs.getLong("followers_count"), rs.getLong("following_count"), rs.getBoolean("search_indexable")));
        return r.isEmpty() ? null : r.get(0);
    }

    /** What a guest can actually see: the projected, visible posts. See docs/guest/API.md for the projection caveat. */
    public long visiblePostsCount(UUID authorId) {
        Long n = jdbc.queryForObject("SELECT count(*) FROM guest_posts p WHERE p.author_id = :a", new MapSqlParameterSource("a", authorId), Long.class);
        return n == null ? 0 : n;
    }

    public List<Keyed> profilePosts(UUID authorId, Instant afterAt, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT p.id, p.published_at FROM guest_posts p
                 WHERE p.author_id = :a AND (p.published_at, p.id) < (:at, :id)
                 ORDER BY p.published_at DESC, p.id DESC LIMIT :limit
                """, new MapSqlParameterSource().addValue("a", authorId).addValue("at", Timestamp.from(afterAt)).addValue("id", afterId).addValue("limit", limit),
                (rs, i) -> new Keyed(rs.getObject("id", UUID.class), inst(rs, "published_at")));
    }

    // ───────────── G8: tags ─────────────

    public List<Keyed> tagPosts(String key, Instant afterAt, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT p.id, p.published_at FROM guest_post_tags t JOIN guest_posts p ON p.id = t.post_id
                 WHERE t.canonical_key = :k AND (p.published_at, p.id) < (:at, :id)
                 ORDER BY p.published_at DESC, p.id DESC LIMIT :limit
                """, new MapSqlParameterSource().addValue("k", key).addValue("at", Timestamp.from(afterAt)).addValue("id", afterId).addValue("limit", limit),
                (rs, i) -> new Keyed(rs.getObject("id", UUID.class), inst(rs, "published_at")));
    }

    /** The tag header, or null when no guest-visible post carries the tag. */
    public TagCountRow tagHeader(String key) {
        List<TagCountRow> r = jdbc.query("SELECT t.canonical_key, max(t.display_name) AS dn, count(*) AS n FROM guest_post_tags t WHERE t.canonical_key = :k GROUP BY t.canonical_key",
                new MapSqlParameterSource("k", key), (rs, i) -> new TagCountRow(rs.getString("canonical_key"), rs.getString("dn"), rs.getLong("n")));
        return r.isEmpty() ? null : r.get(0);
    }

    public List<TagCountRow> searchTags(String prefix, int limit) {
        return jdbc.query("""
                SELECT t.canonical_key, max(t.display_name) AS dn, count(*) AS n FROM guest_post_tags t
                 WHERE starts_with(t.canonical_key, :q) GROUP BY t.canonical_key ORDER BY n DESC, t.canonical_key LIMIT :limit
                """, new MapSqlParameterSource().addValue("q", prefix).addValue("limit", limit),
                (rs, i) -> new TagCountRow(rs.getString("canonical_key"), rs.getString("dn"), rs.getLong("n")));
    }

    public List<TagCountRow> trendingTags(int days, int limit) {
        return jdbc.query("""
                SELECT t.canonical_key, max(t.display_name) AS dn, count(*) AS n
                  FROM guest_post_tags t JOIN guest_posts p ON p.id = t.post_id
                 WHERE p.published_at > now() - make_interval(days => :days)
                 GROUP BY t.canonical_key ORDER BY n DESC, t.canonical_key LIMIT :limit
                """, new MapSqlParameterSource().addValue("days", days).addValue("limit", limit),
                (rs, i) -> new TagCountRow(rs.getString("canonical_key"), rs.getString("dn"), rs.getLong("n")));
    }

    // ───────────── G10/G14: people ─────────────

    public List<PersonRow> searchPeople(String q, String qStrict, int limit) {
        return jdbc.query("""
                SELECT u.id, u.username, u.display_name, u.avatar_url, u.verified, u.followers_count
                  FROM guest_people_search u
                 WHERE starts_with(u.username, :q) OR starts_with(u.handle_key, :q) OR starts_with(lower(u.display_name), :q) OR starts_with(u.name_strict, :qs)
                 ORDER BY u.followers_count DESC, u.id
                 LIMIT :limit
                """, new MapSqlParameterSource().addValue("q", q).addValue("qs", qStrict).addValue("limit", limit),
                (rs, i) -> new PersonRow(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("display_name"), rs.getString("avatar_url"),
                        rs.getBoolean("verified"), rs.getLong("followers_count")));
    }

    /** Popular people: reach score (0 when the stats job has not run), then the live follower count, then the id; all descending. */
    public List<PersonRow> popularPeople(long afterRank, long afterLive, UUID afterId, int limit) {
        return jdbc.query("""
                SELECT u.id, u.username, u.display_name, u.avatar_url, u.verified, u.followers_count, u.rank_followers
                  FROM guest_popular_users u
                 WHERE (u.rank_followers::bigint, u.followers_count::bigint, u.id) < (:rank, :live, :id)
                 ORDER BY u.rank_followers DESC, u.followers_count DESC, u.id DESC LIMIT :limit
                """, new MapSqlParameterSource().addValue("rank", afterRank).addValue("live", afterLive).addValue("id", afterId).addValue("limit", limit),
                (rs, i) -> new PersonRow(rs.getObject("id", UUID.class), rs.getString("username"), rs.getString("display_name"), rs.getString("avatar_url"),
                        rs.getBoolean("verified"), rs.getLong("followers_count")));
    }

    /** The rank key of one popular person (for the cursor). */
    public Map<UUID, Long> rankFollowers(Collection<UUID> ids) {
        Map<UUID, Long> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        jdbc.query("SELECT u.id, u.rank_followers FROM guest_popular_users u WHERE u.id IN (:ids)", new MapSqlParameterSource("ids", ids),
                rs -> { out.put(rs.getObject("id", UUID.class), rs.getLong("rank_followers")); });
        return out;
    }

    // ───────────── visibility probes ─────────────

    /** The ids (of those given) that are guest-visible right now. */
    public java.util.Set<UUID> visibleIds(Collection<UUID> ids) {
        return posts(ids).keySet();
    }

    // ───────────── G11/G12: sitemaps ─────────────

    public record SitemapPost(UUID id, String kind, Instant lastmod) { }

    public record SitemapProfile(String username) { }

    public long indexablePostCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM guest_posts p WHERE p.indexable", new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    public long indexableProfileCount() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM guest_users u WHERE u.search_indexable", new MapSqlParameterSource(), Long.class);
        return n == null ? 0 : n;
    }

    public List<SitemapPost> sitemapPosts(int limit, long offset) {
        return jdbc.query("SELECT p.id, p.kind, p.projected_at FROM guest_posts p WHERE p.indexable ORDER BY p.id LIMIT :limit OFFSET :off",
                new MapSqlParameterSource().addValue("limit", limit).addValue("off", offset),
                (rs, i) -> new SitemapPost(rs.getObject("id", UUID.class), rs.getString("kind"), inst(rs, "projected_at")));
    }

    public List<SitemapProfile> sitemapProfiles(int limit, long offset) {
        return jdbc.query("SELECT u.username FROM guest_users u WHERE u.search_indexable ORDER BY u.id LIMIT :limit OFFSET :off",
                new MapSqlParameterSource().addValue("limit", limit).addValue("off", offset),
                (rs, i) -> new SitemapProfile(rs.getString("username")));
    }
}
