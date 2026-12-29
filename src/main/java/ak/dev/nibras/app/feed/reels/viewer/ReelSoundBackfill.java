package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostBySoundEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraSoundService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.cassandra.core.cql.CqlOperations;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Links reels published before the viewer to the sound they used (v2 extras §A "sound"). The only reliable record of
 * that is the sound library's own usage index ({@code posts_by_sound}): every post registered as a use of a sound.
 * Each indexed post that is a reel gets {@code reel_meta.sound_id} — only where none is recorded, so a re-run is a
 * no-op and nothing set since the viewer shipped is overwritten.
 */
@Slf4j
@Service
public class ReelSoundBackfill {

    public record Report(int soundsScanned, int postsScanned, int reelsLinked, int alreadyLinked) { }

    private final CqlOperations cql;
    private final CassandraSoundService sounds;
    private final PostByIdRepository posts;
    private final ReelMetaStore meta;

    public ReelSoundBackfill(CqlOperations cql, CassandraSoundService sounds, PostByIdRepository posts, ReelMetaStore meta) {
        this.cql = cql; this.sounds = sounds; this.posts = posts; this.meta = meta;
    }

    /** @param maxSounds bound on sounds scanned per call; @param perSound posts read per sound */
    public Report run(int maxSounds, int perSound) {
        List<UUID> soundIds = cql.queryForList("SELECT id FROM sounds_by_id LIMIT " + Math.max(1, Math.min(maxSounds, 50_000)), UUID.class);
        return run(soundIds, perSound);
    }

    Report run(List<UUID> soundIds, int perSound) {
        int scannedPosts = 0, linked = 0, already = 0;
        for (UUID soundId : soundIds) {
            List<PostBySoundEntity> uses;
            try { uses = sounds.postsUsingSound(soundId, Math.max(1, Math.min(perSound, 5_000))); }
            catch (Exception e) { log.debug("[REELS-SOUNDS] sound {} skipped: {}", soundId, e.getMessage()); continue; }
            if (uses.isEmpty()) continue;
            scannedPosts += uses.size();
            Map<UUID, PostByIdEntity> byId = new HashMap<>();
            posts.findAllById(uses.stream().map(PostBySoundEntity::getPostId).filter(Objects::nonNull).distinct().toList())
                    .forEach(p -> byId.put(p.getId(), p));
            for (PostBySoundEntity u : uses) {
                PostByIdEntity p = byId.get(u.getPostId());
                if (p == null || !"REEL".equalsIgnoreCase(p.getPostType())) continue;
                if (meta.recordSoundIfMissing(p.getId(), p.getAuthorId(), soundId)) linked++; else already++;
            }
        }
        log.info("[REELS-SOUNDS] backfill: {} sounds, {} posts, {} reels linked, {} already linked", soundIds.size(), scannedPosts, linked, already);
        return new Report(soundIds.size(), scannedPosts, linked, already);
    }
}
