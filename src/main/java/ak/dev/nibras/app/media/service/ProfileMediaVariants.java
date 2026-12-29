package ak.dev.nibras.app.media.service;

import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Optimized-image variants for avatars and profile covers (docs/media/IMAGE_OPTIMIZATION.md §clients): the same
 * {@code opt*} variant map, ThumbHash and dominant colour posts and stories carry, so clients can show a sharp, small,
 * AVIF/WebP avatar instead of the one legacy URL.
 *
 * <p>Zero cost unless the image pipeline is ACTIVE (otherwise no {@code opt*} variants exist and the legacy
 * {@code avatarUrl} / {@code avatarThumbUrl} / {@code coverImageUrl} stay the answer). Profiles are mapped one at a time in
 * many lists, so answers are cached per asset for 60 s. A moderation-held asset yields an empty map and no placeholder.</p>
 */
@Slf4j
@Component
public class ProfileMediaVariants {

    /** Additive, nullable block on {@code ProfileResponse}: {@code variants} keys are the client keys (optMediumWebp, thumb, …). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ProfileMedia(Map<String, String> variants, String thumbhash, String dominantColor, String blurhash) { }

    private static final long TTL_MS = 60_000;
    private static final int MAX = 20_000;

    private final ImageOptimizationProperties props;
    private final MediaVariantHydrator hydrator;
    private record Cached(ProfileMedia media, long at) { }
    private final Map<UUID, Cached> cache = new ConcurrentHashMap<>();

    public ProfileMediaVariants(ImageOptimizationProperties props, MediaVariantHydrator hydrator) {
        this.props = props; this.hydrator = hydrator;
    }

    /** Media blocks for these asset ids (nulls ignored); empty when the pipeline is not ACTIVE or nothing is known. */
    public Map<UUID, ProfileMedia> of(UUID... assetIds) {
        if (!props.active() || assetIds == null) return Map.of();
        long now = System.currentTimeMillis();
        Map<UUID, ProfileMedia> out = new HashMap<>();
        Set<UUID> missing = new HashSet<>();
        for (UUID id : assetIds) {
            if (id == null) continue;
            Cached c = cache.get(id);
            if (c != null && now - c.at() < TTL_MS) { if (c.media() != null) out.put(id, c.media()); }
            else missing.add(id);
        }
        if (!missing.isEmpty()) {
            try {
                Map<UUID, MediaVariantHydrator.VariantSet> sets = hydrator.load(missing);
                if (cache.size() > MAX) cache.clear();
                for (UUID id : missing) {
                    MediaVariantHydrator.VariantSet s = sets.get(id);
                    ProfileMedia m = s == null ? null : s.hidden()
                            ? new ProfileMedia(Map.of(), null, null, null)
                            : new ProfileMedia(s.variants(), s.thumbhash(), s.dominantColor(), s.blurhash());
                    cache.put(id, new Cached(m, now));
                    if (m != null) out.put(id, m);
                }
            } catch (RuntimeException e) {
                log.debug("[MEDIA] profile variants skipped: {}", e.getMessage());   // cosmetic: never fail a profile over a variant map
            }
        }
        return out;
    }

    /** A changed avatar / cover must not be served from the cache. */
    public void invalidate(UUID assetId) { if (assetId != null) cache.remove(assetId); }
}
