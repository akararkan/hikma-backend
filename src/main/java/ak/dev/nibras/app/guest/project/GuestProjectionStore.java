package ak.dev.nibras.app.guest.project;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The ONLY writer of the guest projection tables (guest_post_state, guest_post_media_rows, guest_reel_rank), on the MAIN pool.
 * The guest API itself never touches these tables (it reads the views as guest_reader).
 */
@Repository
public class GuestProjectionStore {

    private final NamedParameterJdbcTemplate jdbc;

    public GuestProjectionStore(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record State(UUID postId, UUID authorId, String kind, String caption, String language, Instant publishedAt, long likeCount,
                        long commentCount, boolean noindex, boolean ageRestricted, boolean visible) { }

    public record Media(int position, String kind, String url, Integer width, Integer height, Integer durationMs, String thumbnailUrl, String hlsUrl) { }

    public record Ranked(UUID postId, double score) { }

    public boolean exists(UUID postId) {
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM guest_post_state WHERE post_id = :id)", new MapSqlParameterSource("id", postId), Boolean.class);
        return Boolean.TRUE.equals(b);
    }

    /** One transaction: the state row and its media rows change together, so a reader never sees a post with half its files. */
    @Transactional
    public void save(State s, List<Media> media) {
        jdbc.update("""
                INSERT INTO guest_post_state (post_id, author_id, kind, caption, language, published_at, expires_at, like_count, comment_count,
                                              noindex, age_restricted, visible, projected_at)
                VALUES (:id, :author, :kind, :caption, :language, :pub, NULL, :likes, :comments, :noindex, :age, :visible, now())
                ON CONFLICT (post_id) DO UPDATE SET author_id = EXCLUDED.author_id, kind = EXCLUDED.kind, caption = EXCLUDED.caption,
                    language = EXCLUDED.language, published_at = EXCLUDED.published_at, expires_at = NULL, like_count = EXCLUDED.like_count,
                    comment_count = EXCLUDED.comment_count, noindex = EXCLUDED.noindex, age_restricted = EXCLUDED.age_restricted,
                    visible = EXCLUDED.visible, projected_at = now()
                """, new MapSqlParameterSource().addValue("id", s.postId()).addValue("author", s.authorId()).addValue("kind", s.kind())
                .addValue("caption", s.caption()).addValue("language", s.language())
                .addValue("pub", s.publishedAt() == null ? null : Timestamp.from(s.publishedAt()))
                .addValue("likes", (int) Math.min(Integer.MAX_VALUE, Math.max(0, s.likeCount())))
                .addValue("comments", (int) Math.min(Integer.MAX_VALUE, Math.max(0, s.commentCount())))
                .addValue("noindex", s.noindex()).addValue("age", s.ageRestricted()).addValue("visible", s.visible()));
        jdbc.update("DELETE FROM guest_post_media_rows WHERE post_id = :id", new MapSqlParameterSource("id", s.postId()));
        for (Media m : media) {
            jdbc.update("""
                    INSERT INTO guest_post_media_rows (post_id, position, kind, url, width, height, duration_ms, thumbnail_url, hls_url)
                    VALUES (:id, :pos, :kind, :url, :w, :h, :d, :thumb, :hls)
                    """, new MapSqlParameterSource().addValue("id", s.postId()).addValue("pos", m.position()).addValue("kind", m.kind()).addValue("url", m.url())
                    .addValue("w", m.width()).addValue("h", m.height()).addValue("d", m.durationMs()).addValue("thumb", m.thumbnailUrl()).addValue("hls", m.hlsUrl()));
        }
    }

    /** Purge: the post disappears from guests now (the views stop returning it on the next request). */
    public int hidePost(UUID postId) {
        return jdbc.update("UPDATE guest_post_state SET visible = false WHERE post_id = :id AND visible", new MapSqlParameterSource("id", postId));
    }

    public int hideAuthor(UUID authorId) {
        return jdbc.update("UPDATE guest_post_state SET visible = false WHERE author_id = :a AND visible", new MapSqlParameterSource("a", authorId));
    }

    /** Posts whose projected media mention this asset id (media URLs contain the asset id). */
    public List<UUID> postsOfAsset(UUID assetId) {
        return jdbc.queryForList("SELECT DISTINCT post_id FROM guest_post_media_rows WHERE position(:needle in url) > 0 OR position(:needle in coalesce(thumbnail_url, '')) > 0 OR position(:needle in coalesce(hls_url, '')) > 0",
                new MapSqlParameterSource("needle", "/" + assetId + "/"), UUID.class);
    }

    public List<UUID> postsOfAuthor(UUID authorId, int limit) {
        return jdbc.queryForList("SELECT post_id FROM guest_post_state WHERE author_id = :a ORDER BY projected_at LIMIT :n",
                new MapSqlParameterSource().addValue("a", authorId).addValue("n", limit), UUID.class);
    }

    public boolean authorIsGuestVisible(UUID authorId) {
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM guest_users WHERE id = :a)", new MapSqlParameterSource("a", authorId), Boolean.class);
        return Boolean.TRUE.equals(b);
    }

    /** Projected rows to re-check: visible ones first (oldest projection first), then hidden ones of authors who are visible again. */
    public List<UUID> recheckBatch(int visibleLimit, int hiddenLimit) {
        List<UUID> out = new ArrayList<>(jdbc.queryForList("SELECT post_id FROM guest_post_state WHERE visible ORDER BY projected_at LIMIT :n", new MapSqlParameterSource("n", visibleLimit), UUID.class));
        out.addAll(jdbc.queryForList("""
                SELECT s.post_id FROM guest_post_state s
                 WHERE NOT s.visible AND s.projected_at > now() - interval '30 days' AND EXISTS (SELECT 1 FROM guest_users u WHERE u.id = s.author_id)
                 ORDER BY s.projected_at LIMIT :n
                """, new MapSqlParameterSource("n", hiddenLimit), UUID.class));
        return out;
    }

    /** Replaces one language list: upsert the new order, then delete what this run did not write (now() is the transaction start). */
    @Transactional
    public void replaceRank(String language, List<Ranked> ranked) {
        int rank = 0;
        for (Ranked r : ranked) {
            jdbc.update("""
                    INSERT INTO guest_reel_rank (language, post_id, rank, score, computed_at) VALUES (:l, :p, :r, :s, now())
                    ON CONFLICT (language, post_id) DO UPDATE SET rank = EXCLUDED.rank, score = EXCLUDED.score, computed_at = now()
                    """, new MapSqlParameterSource().addValue("l", language).addValue("p", r.postId()).addValue("r", rank++).addValue("s", r.score()));
        }
        jdbc.update("DELETE FROM guest_reel_rank WHERE language = :l AND computed_at < now()", new MapSqlParameterSource("l", language));
    }

    /** Hidden rows nobody has refreshed for 30 days are removed so the table does not grow without bound. */
    public int pruneOld() {
        return jdbc.update("DELETE FROM guest_post_state WHERE NOT visible AND projected_at < now() - interval '30 days'", new MapSqlParameterSource());
    }
}
