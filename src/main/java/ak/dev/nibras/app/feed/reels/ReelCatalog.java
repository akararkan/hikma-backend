package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.common.util.HashtagExtractor;
import ak.dev.nibras.app.feed.core.FeedMath;
import ak.dev.nibras.app.feed.core.LanguageDetector;
import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Bulk reader of what the engine needs to know about a Reel beyond its counters: audience, status, topic,
 * duration, language and the near-duplicate key.
 *
 * <p><b>Degraded behaviours (honest):</b></p>
 * <ul>
 *   <li><b>duration</b> comes from {@code media_assets.duration_ms} of the Reel's first video; legacy Reels without
 *       a media id fall back to {@value #DEFAULT_DURATION_MS} ms and are bucketed accordingly;</li>
 *   <li><b>near-duplicates</b>: there is no perceptual hash in the platform, so the key is the media asset's
 *       {@code content_hash} (byte-identical re-uploads); a Reel with no stored hash has no duplicate key;</li>
 *   <li><b>same news event</b>: no event clustering exists, so the cluster key is the Reel's first hashtag — two
 *       Reels about {@code #gaza} are not stacked in one batch (§14.9);</li>
 *   <li><b>language</b> is detected from the caption by script ({@link LanguageDetector}); a caption-less Reel has none.</li>
 * </ul>
 */
@Slf4j
@Component
public class ReelCatalog {

    public static final long DEFAULT_DURATION_MS = 30_000L;

    /** One Reel as the engine sees it. */
    public record ReelMeta(UUID id, UUID creatorId, String status, String visibility, Integer topicId, String text,
                           Instant createdAt, long durationMs, boolean durationKnown, String dupKey, String clusterKey,
                           String language, String bucket) { }

    private final PostByIdRepository posts;
    private final ReelStore store;
    private final FeedProperties props;

    public ReelCatalog(PostByIdRepository posts, ReelStore store, FeedProperties props) {
        this.posts = posts; this.store = store; this.props = props;
    }

    /** Only posts of type REEL are returned; unknown ids are absent. */
    public Map<UUID, ReelMeta> load(Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) return Map.of();
        List<UUID> all = new ArrayList<>(new LinkedHashSet<>(ids));
        List<PostByIdEntity> rows = new ArrayList<>(all.size());
        for (int i = 0; i < all.size(); i += 100) {
            try {
                posts.findAllById(all.subList(i, Math.min(all.size(), i + 100))).forEach(rows::add);
            } catch (Exception e) {
                log.debug("[REELS] catalog read failed: {}", e.getMessage());
            }
        }
        Map<UUID, UUID> mediaOf = new HashMap<>();
        for (PostByIdEntity p : rows) {
            if (!"REEL".equalsIgnoreCase(p.getPostType())) continue;
            UUID m = firstVideoMediaId(p);
            if (m != null) mediaOf.put(p.getId(), m);
        }
        Map<UUID, ReelStore.MediaInfo> media = Map.of();
        try { media = store.mediaInfo(mediaOf.values()); } catch (Exception e) { log.debug("[REELS] media info unavailable: {}", e.getMessage()); }

        Map<UUID, ReelMeta> out = new LinkedHashMap<>();
        for (PostByIdEntity p : rows) {
            if (!"REEL".equalsIgnoreCase(p.getPostType())) continue;
            // a reel with no linked media asset (legacy / JSON-created) has no entry: never media.get(null) — the map can be
            // immutable (Map.of() when there was nothing to look up) and its get(null) throws, which broke every single-reel read.
            UUID mediaId = mediaOf.get(p.getId());
            ReelStore.MediaInfo mi = mediaId == null ? null : media.get(mediaId);
            boolean known = mi != null && mi.durationMs() > 0;
            long dur = known ? mi.durationMs() : DEFAULT_DURATION_MS;
            String lang = LanguageDetector.detect(p.getTextContent()).language();
            String cluster = firstHashtag(p.getTextContent());
            out.put(p.getId(), new ReelMeta(p.getId(), p.getAuthorId(), p.getStatus(), p.getVisibility(), p.getTopicId(),
                    p.getTextContent(), p.getCreatedAt(), dur, known,
                    mi != null && mi.contentHash() != null && !mi.contentHash().isBlank() ? mi.contentHash() : null,
                    cluster, lang, FeedMath.durationBucket(dur, props.getReels().getDurationBucketsSec())));
        }
        return out;
    }

    static UUID firstVideoMediaId(PostByIdEntity p) {
        List<String> ids = p.getMediaIds(), types = p.getMediaTypes();
        if (ids == null || ids.isEmpty()) return null;
        int idx = 0;
        if (types != null) {
            for (int i = 0; i < Math.min(types.size(), ids.size()); i++) {
                if ("VIDEO".equalsIgnoreCase(types.get(i))) { idx = i; break; }
            }
        }
        try {
            String s = ids.get(Math.min(idx, ids.size() - 1));
            return s == null || s.isBlank() ? null : UUID.fromString(s);
        } catch (Exception e) {
            return null;
        }
    }

    static String firstHashtag(String text) {
        if (text == null) return null;
        try {
            Set<String> tags = HashtagExtractor.extract(text);
            return tags == null || tags.isEmpty() ? null : tags.iterator().next().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }
}
