package ak.dev.nibras.app.media.service;

import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Read-side bulk join from asset ids to client variant maps: exactly ONE
 * Postgres IN-query for renditions and ONE for asset status per page — the
 * same discipline as {@code PostHydrator}'s counter loads, never a per-row
 * point read. An empty id set costs zero queries.
 *
 * <p>Failure-soft: if Postgres hiccups, callers get an empty map and the DTOs
 * simply ship without variants (legacy URLs still render).</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MediaVariantHydrator {

    private final MediaAssetRepository assetRepo;
    private final MediaRenditionRepository renditionRepo;
    private final MediaCdnRewriter cdnRewriter;
    /** Quarantine hold (inert unless a workflow / second-opinion mode is enforcing). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.moderation.safety.MediaHoldService holds;
    /** Optimized-image pipeline (placeholders). Absent / not ACTIVE → no extra query, legacy shape. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.media.image.ImageStore imageStore;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ak.dev.nibras.app.media.image.ImageOptimizationProperties imageProps;

    /**
     * @param variants   client variant map ({@link MediaVariants} keys)
     * @param processing true while a video's ladder is still being produced
     * @param blurhash   compact placeholder hash, when one was computed
     * @param thumbhash  ThumbHash placeholder (optimized-image pipeline, ACTIVE mode only), else null
     * @param dominantColor {@code #rrggbb} of the optimized image, else null
     */
    public record VariantSet(Map<String, String> variants, boolean processing,
                             Integer width, Integer height, Integer durationMs,
                             String blurhash, boolean hidden, String thumbhash, String dominantColor) {

        /** Pre-moderation, pre-optimization shape: a visible set. */
        public VariantSet(Map<String, String> variants, boolean processing, Integer width, Integer height, Integer durationMs, String blurhash) {
            this(variants, processing, width, height, durationMs, blurhash, false, null, null);
        }

        public VariantSet(Map<String, String> variants, boolean processing, Integer width, Integer height, Integer durationMs, String blurhash, boolean hidden) {
            this(variants, processing, width, height, durationMs, blurhash, hidden, null, null);
        }

        /** An asset the quarantine workflow has not approved: no URLs, no placeholder (a blur of a rejected image is still a hint). */
        public static VariantSet quarantined(Integer width, Integer height, Integer durationMs) {
            return new VariantSet(Map.of(), true, width, height, durationMs, null, true);
        }

        /** Best playable PROGRESSIVE video URL for this set, or null. */
        public String bestVideoUrl() {
            return MediaVariants.bestVideoUrl(variants);
        }

        /** Adaptive (HLS master) URL for HLS-aware players, or null. */
        public String hlsUrl() {
            return MediaVariants.hlsUrl(variants);
        }
    }

    /** Bulk-load variant sets for a page of asset ids. Never throws. */
    public Map<UUID, VariantSet> load(Set<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) return Map.of();
        try {
            Map<UUID, List<MediaRendition>> byAsset = new HashMap<>();
            for (MediaRendition r : renditionRepo.findByIdMediaIdIn(assetIds)) {
                byAsset.computeIfAbsent(r.getId().getMediaId(), k -> new ArrayList<>()).add(r);
            }
            Map<UUID, VariantSet> out = new HashMap<>();
            List<MediaAsset> found = new ArrayList<>();
            assetRepo.findAllById(assetIds).forEach(found::add);
            Set<UUID> blocked = Set.of();
            if (holds != null && holds.anyEnforcing()) {
                Map<UUID, java.time.LocalDateTime> created = new HashMap<>();
                for (MediaAsset a : found) created.put(a.getId(), a.getCreatedAt());
                blocked = holds.blockedAmong(created);
            }
            Map<UUID, ak.dev.nibras.app.media.image.ImageModel.Placeholder> placeholders = Map.of();
            if (imageStore != null && imageProps != null && imageProps.active()) {
                try {
                    Set<UUID> visible = new java.util.HashSet<>();
                    for (MediaAsset a : found) if (!blocked.contains(a.getId())) visible.add(a.getId());
                    placeholders = imageStore.placeholders(visible);
                } catch (Exception e) {
                    log.debug("[MEDIA-HYDRATE] placeholder load skipped: {}", e.getMessage());   // cosmetic: never fail a feed over a blur
                }
            }
            for (MediaAsset a : found) {
                if (blocked.contains(a.getId())) {
                    out.put(a.getId(), VariantSet.quarantined(a.getWidth(), a.getHeight(), a.getDurationMs()));
                    continue;
                }
                List<MediaRendition> renditions = byAsset.getOrDefault(a.getId(), List.of());
                out.put(a.getId(), new VariantSet(
                        rewriteAll(MediaVariants.toClientMap(renditions)),
                        a.getStatus() == MediaStatus.PROCESSING,
                        a.getWidth(), a.getHeight(), a.getDurationMs(),
                        a.getBlurhash(), false,
                        placeholders.containsKey(a.getId()) && "thumbhash".equalsIgnoreCase(placeholders.get(a.getId()).type()) ? placeholders.get(a.getId()).value() : null,
                        placeholders.containsKey(a.getId()) ? placeholders.get(a.getId()).dominantColor() : null));
            }
            return out;
        } catch (Exception ex) {
            log.warn("[MEDIA-HYDRATE] variant load failed for {} asset(s): {}",
                    assetIds.size(), ex.getMessage());
            return Map.of();
        }
    }

    /** CDN base applied at read time (no-op map reuse when unconfigured). */
    private Map<String, String> rewriteAll(Map<String, String> variants) {
        if (!cdnRewriter.active() || variants.isEmpty()) return variants;
        Map<String, String> out = new java.util.LinkedHashMap<>(variants.size());
        variants.forEach((k, v) -> out.put(k, cdnRewriter.rewrite(v)));
        return out;
    }

    /** Parse helper for the string ids Cassandra rows carry ("" → null). */
    public static UUID parseAssetId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Collect the non-null asset ids from a batch of raw string ids. */
    public static Set<UUID> collect(Collection<String> rawIds) {
        Set<UUID> out = new java.util.HashSet<>();
        if (rawIds == null) return out;
        for (String raw : rawIds) {
            UUID id = parseAssetId(raw);
            if (id != null) out.add(id);
        }
        return out;
    }
}
