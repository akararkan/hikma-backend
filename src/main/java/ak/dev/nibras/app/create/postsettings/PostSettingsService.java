package ak.dev.nibras.app.create.postsettings;

import ak.dev.nibras.app.feed.reels.viewer.ReelDownloadService;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The three choices a creator makes per post in the Create flow (docs/create/CREATE_FLOW.md section 6.1): comments off, hide
 * the like count, allow downloads. All default OFF/false except nothing is hidden.
 *
 * <p>Storage: every post has a row in {@code post_settings}; a REEL additionally keeps the same choices in {@code reel_meta}
 * (the Reels viewer reads them there). Reads take the union (OR) of the two, so a choice made through either door holds.</p>
 */
@Service
public class PostSettingsService {

    public record Settings(boolean commentsOff, boolean hideLikeCount, boolean allowDownload) {
        public static final Settings DEFAULT = new Settings(false, false, false);
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectProvider<ReelMetaStore> reelMeta;
    private final ObjectProvider<ReelDownloadService> downloads;

    public PostSettingsService(NamedParameterJdbcTemplate jdbc, ObjectProvider<ReelMetaStore> reelMeta,
                               ObjectProvider<ReelDownloadService> downloads) {
        this.jdbc = jdbc; this.reelMeta = reelMeta; this.downloads = downloads;
    }

    // ── reads ─────────────────────────────────────────────────────────────────

    public Settings get(UUID postId) {
        return bulk(List.of(postId)).getOrDefault(postId, Settings.DEFAULT);
    }

    /** One query for post_settings and one for reel_meta, whatever the page size. Posts with no row are absent from the map. */
    public Map<UUID, Settings> bulk(Collection<UUID> postIds) {
        if (postIds == null || postIds.isEmpty()) return Map.of();
        UUID[] ids = new LinkedHashSet<>(postIds).toArray(new UUID[0]);
        Map<UUID, Settings> out = new HashMap<>();
        jdbc.query("SELECT post_id, comments_off, hide_like_count, allow_download FROM post_settings WHERE post_id = ANY(:ids)",
                new MapSqlParameterSource("ids", ids), rs -> {
                    out.put(rs.getObject(1, UUID.class), new Settings(rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4)));
                });
        ReelMetaStore rm = reelMeta.getIfAvailable();
        if (rm != null) {
            try {
                for (Map.Entry<UUID, ReelMetaStore.Meta> e : rm.bulk(List.of(ids)).entrySet()) {
                    ReelMetaStore.Meta m = e.getValue();
                    Settings cur = out.getOrDefault(e.getKey(), Settings.DEFAULT);
                    out.put(e.getKey(), new Settings(cur.commentsOff() || m.commentsOff(), cur.hideLikeCount() || m.hideLikeCounts(),
                            cur.allowDownload() || m.downloadAllowed()));
                }
            } catch (RuntimeException ignored) { /* reel_meta unavailable: the post_settings answer stands */ }
        }
        return out;
    }

    public boolean commentsOff(UUID postId) { return get(postId).commentsOff(); }

    public boolean allowDownload(UUID postId) { return get(postId).allowDownload(); }

    // ── writes ────────────────────────────────────────────────────────────────

    /**
     * Sets the given choices (null = leave as is). For a reel the same values go to {@code reel_meta}. Turning downloads OFF
     * deletes every cached copy at once.
     */
    public Settings apply(UUID postId, UUID authorId, boolean reel, Boolean commentsOff, Boolean hideLikeCount, Boolean allowDownload) {
        if (commentsOff == null && hideLikeCount == null && allowDownload == null) return get(postId);
        jdbc.update("""
                INSERT INTO post_settings (post_id, author_id, comments_off, hide_like_count, allow_download)
                VALUES (:p, :a, COALESCE(:c, false), COALESCE(:h, false), COALESCE(:d, false))
                ON CONFLICT (post_id) DO UPDATE SET
                  comments_off    = COALESCE(:c, post_settings.comments_off),
                  hide_like_count = COALESCE(:h, post_settings.hide_like_count),
                  allow_download  = COALESCE(:d, post_settings.allow_download),
                  updated_at      = now()
                """, new MapSqlParameterSource().addValue("p", postId).addValue("a", authorId)
                .addValue("c", commentsOff).addValue("h", hideLikeCount).addValue("d", allowDownload));
        ReelMetaStore rm = reelMeta.getIfAvailable();
        if (reel && rm != null) {
            // turning comments back on only undoes an OFF: a reel limited to followers must not be opened to everyone by a "false"
            String policy = commentsOff == null ? null : commentsOff ? "OFF" : (wasOff(rm, postId) ? "EVERYONE" : null);
            rm.updateSettings(postId, authorId, null, hideLikeCount, policy, null, null, allowDownload, null);
        }
        if (Boolean.FALSE.equals(allowDownload)) revokeDownloads(postId);
        return get(postId);
    }

    private static boolean wasOff(ReelMetaStore rm, UUID postId) {
        try {
            ReelMetaStore.Meta m = rm.bulk(List.of(postId)).get(postId);
            return m != null && m.commentsOff();
        } catch (RuntimeException e) {
            return true;       // cannot tell: keep the old behaviour (comments back on)
        }
    }

    public void delete(UUID postId) {
        jdbc.update("DELETE FROM post_settings WHERE post_id = :p", new MapSqlParameterSource("p", postId));
        revokeDownloads(postId);
    }

    /** Account erasure: the author's rows go, and so do any cached download copies of those posts. */
    public int deleteByAuthor(UUID authorId) {
        List<UUID> ids = jdbc.query("SELECT post_id FROM post_settings WHERE author_id = :a", new MapSqlParameterSource("a", authorId),
                (rs, i) -> rs.getObject(1, UUID.class));
        for (UUID id : ids) revokeDownloads(id);
        return jdbc.update("DELETE FROM post_settings WHERE author_id = :a", new MapSqlParameterSource("a", authorId));
    }

    private void revokeDownloads(UUID postId) {
        ReelDownloadService d = downloads.getIfAvailable();
        if (d != null) {
            try { d.revoke(postId); } catch (RuntimeException ignored) { /* nothing cached, or storage unavailable: harmless */ }
        }
    }
}
