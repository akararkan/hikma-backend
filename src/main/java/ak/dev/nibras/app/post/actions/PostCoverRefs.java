package ak.dev.nibras.app.post.actions;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Which post picked which owned picture as its cover ({@code post_cover_refs}, Liquibase 049). A custom cover is a separate asset from
 * the post's photos, so "Delete forever" has to remove it too; but the author may have chosen the same picture for two posts, so a
 * cover file is removed only when no OTHER post still references it. Ids only, no text. Best effort: a failure never fails an edit.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostCoverRefs {

    private final NamedParameterJdbcTemplate jdbc;

    public void register(UUID postId, UUID assetId) {
        try {
            jdbc.update("INSERT INTO post_cover_refs (post_id, asset_id) VALUES (:p, :a) ON CONFLICT DO NOTHING",
                    new MapSqlParameterSource().addValue("p", postId).addValue("a", assetId));
        } catch (Exception e) {
            log.warn("[POST-COVER] reference of {} not recorded ({})", postId, e.getClass().getSimpleName());
        }
    }

    /** This post no longer uses the asset as its cover. */
    public void release(UUID postId, UUID assetId) {
        try {
            jdbc.update("DELETE FROM post_cover_refs WHERE post_id = :p AND asset_id = :a",
                    new MapSqlParameterSource().addValue("p", postId).addValue("a", assetId));
        } catch (Exception e) {
            log.warn("[POST-COVER] reference of {} not released ({})", postId, e.getClass().getSimpleName());
        }
    }

    /** True when the asset is a cover of this post and of no other post (so its file is this post's to remove). */
    public boolean exclusiveTo(UUID postId, UUID assetId) {
        try {
            Integer mine = jdbc.queryForObject("SELECT count(*) FROM post_cover_refs WHERE post_id = :p AND asset_id = :a",
                    new MapSqlParameterSource().addValue("p", postId).addValue("a", assetId), Integer.class);
            Integer others = jdbc.queryForObject("SELECT count(*) FROM post_cover_refs WHERE asset_id = :a AND post_id <> :p",
                    new MapSqlParameterSource().addValue("p", postId).addValue("a", assetId), Integer.class);
            if (mine == null || mine == 0 || (others != null && others > 0)) return false;
            // a picture the owner also wears as profile photo or profile cover is not this post's to delete
            Integer profile = jdbc.queryForObject(
                    "SELECT count(*) FROM user_profiles WHERE avatar_url LIKE :like OR avatar_s3_key LIKE :like OR cover_image_url LIKE :like",
                    new MapSqlParameterSource("like", "%" + assetId + "%"), Integer.class);
            return profile == null || profile == 0;
        } catch (Exception e) {
            log.warn("[POST-COVER] could not check the references of {} ({}); keeping the file", postId, e.getClass().getSimpleName());
            return false;
        }
    }

    /** Every cover asset this post registered. */
    public List<UUID> of(UUID postId) {
        try {
            return jdbc.query("SELECT asset_id FROM post_cover_refs WHERE post_id = :p", new MapSqlParameterSource("p", postId),
                    (rs, i) -> rs.getObject("asset_id", UUID.class));
        } catch (Exception e) {
            log.warn("[POST-COVER] covers of {} not read ({})", postId, e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** The post is gone: drop all its references. */
    public void clear(UUID postId) {
        try {
            jdbc.update("DELETE FROM post_cover_refs WHERE post_id = :p", new MapSqlParameterSource("p", postId));
        } catch (Exception e) {
            log.warn("[POST-COVER] references of {} not cleared ({})", postId, e.getClass().getSimpleName());
        }
    }
}
