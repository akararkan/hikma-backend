package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.settings.data.erasure.AccountErasure;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Account erasure for the Reels viewer (docs/privacy/ACCOUNT_ERASURE.md): the user's reposts, the viewer metadata of
 * their reels (the reels themselves go with the post deletion step), their handle history, save collections, creator
 * defaults and remix jobs. Idempotent. (Watermarked download copies are deleted with the reel.)
 */
@Component
public class ReelViewerErasureStep implements AccountErasure.Step {

    private final NamedParameterJdbcTemplate jdbc;
    private ObjectProvider<S3StorageService> storage;

    public ReelViewerErasureStep(NamedParameterJdbcTemplate jdbc) { this.jdbc = jdbc; }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setStorage(ObjectProvider<S3StorageService> storage) { this.storage = storage; }

    @Override public String name() { return "reels.viewer"; }

    @Override public AccountErasure.Phase phase() { return AccountErasure.Phase.ERASE; }

    @Override
    public void run(UUID userId) {
        MapSqlParameterSource p = new MapSqlParameterSource("u", userId);
        // watermarked download copies of the user's reels: objects first (keys come from rows we delete next)
        S3StorageService s3 = storage == null ? null : storage.getIfAvailable();
        for (String key : jdbc.query("""
                SELECT d.storage_key FROM reel_downloads d JOIN reel_meta m ON m.reel_id = d.reel_id
                 WHERE m.author_id = :u AND d.storage_key IS NOT NULL
                """, p, (rs, i) -> rs.getString(1))) {
            try { if (s3 != null) s3.delete(key); } catch (Exception ignored) { /* the row goes anyway; retry-safe */ }
        }
        jdbc.update("DELETE FROM reel_downloads WHERE reel_id IN (SELECT reel_id FROM reel_meta WHERE author_id = :u)", p);
        jdbc.update("DELETE FROM reel_translations WHERE reel_id IN (SELECT reel_id FROM reel_meta WHERE author_id = :u)", p);
        jdbc.update("DELETE FROM reel_reposts WHERE user_id = :u OR author_id = :u", p);
        jdbc.update("DELETE FROM reel_meta WHERE author_id = :u", p);
        jdbc.update("DELETE FROM user_handle_history WHERE user_id = :u", p);
        // v2 extras (migration 023): collections registry, creator defaults, remix jobs, cached download copies' rows
        jdbc.update("DELETE FROM save_collections WHERE user_id = :u", p);
        jdbc.update("DELETE FROM reel_creator_settings WHERE user_id = :u", p);
        jdbc.update("DELETE FROM reel_remixes WHERE remixer_id = :u OR source_author_id = :u", p);
    }
}
