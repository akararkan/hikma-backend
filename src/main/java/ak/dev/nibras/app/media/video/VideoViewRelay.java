package ak.dev.nibras.app.media.video;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Connects post and Reel view events to {@code media_videos.view_count} (the counter AV1 promotion is gated on).
 *
 * <p>A post knows its media as a list of asset-id strings in {@code posts_by_id.media_ids}, and a pipeline video's id IS its
 * asset id, so the mapping needs no reverse lookup: read the post once, bump every VIDEO it carries. Both entry points —
 * {@code CassandraViewService.recordView} (post views) and {@code ReelEventService} (qualified Reel views) — call
 * {@link #onPostViewed}. A viewer counts once per post per week here as well, so watching the same video as a post and as
 * a Reel is one view, and a refresh storm is not a popularity signal.</p>
 *
 * <p>Failure-isolated: a view must never fail because the video counter could not be bumped.</p>
 */
@Slf4j
@Component
public class VideoViewRelay {

    static final Duration DEDUPE = Duration.ofDays(7);

    private final VideoProperties props;
    private final PostByIdRepository posts;
    private final VideoService videos;
    private final StringRedisTemplate redis;

    public VideoViewRelay(VideoProperties props, PostByIdRepository posts, VideoService videos, StringRedisTemplate redis) {
        this.props = props; this.posts = posts; this.videos = videos; this.redis = redis;
    }

    public void onPostViewed(UUID postId, UUID viewerId) {
        if (postId == null || viewerId == null || props.off()) return;      // OFF: zero cost, nothing read
        try {
            if (alreadyCounted(postId, viewerId)) return;
            posts.findById(postId).ifPresent(p -> bump(p));
        } catch (Exception e) {
            log.debug("[VIDEO-VIEW] skipped for post {}: {}", postId, e.getMessage());
        }
    }

    private void bump(PostByIdEntity p) {
        List<String> ids = p.getMediaIds();
        List<String> types = p.getMediaTypes();
        if (ids == null) return;
        for (int i = 0; i < ids.size(); i++) {
            String type = types != null && i < types.size() ? types.get(i) : null;
            if (type == null || !type.toUpperCase(Locale.ROOT).startsWith("VIDEO")) continue;
            UUID id = parse(ids.get(i));
            if (id != null) videos.recordView(id);
        }
    }

    private boolean alreadyCounted(UUID postId, UUID viewerId) {
        try {
            Boolean first = redis.opsForValue().setIfAbsent("vview:" + postId + ":" + viewerId, "1", DEDUPE);
            return Boolean.FALSE.equals(first);
        } catch (Exception e) {
            return false;                                   // Redis down: count (a rare double count beats a lost signal)
        }
    }

    private static UUID parse(String raw) {
        try { return raw == null || raw.isBlank() ? null : UUID.fromString(raw); } catch (IllegalArgumentException e) { return null; }
    }
}
