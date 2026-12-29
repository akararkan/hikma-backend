package ak.dev.nibras.app.guest.project;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.guest.api.GuestText;
import ak.dev.nibras.app.guest.api.GuestUrls;
import ak.dev.nibras.app.guest.rules.GuestRules;
import ak.dev.nibras.app.media.dto.MediaVariants;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostCounterEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Decides, from the Cassandra source of truth, whether a post or reel may be shown to a guest, and writes the PostgreSQL projection the
 * guest views read (docs/guest/DESIGN.md decisions A and B). The decision uses {@link GuestRules#itemGuestVisible} (the Java port of
 * {@code itemGuestVisible}, golden-tested) and FAILS CLOSED: a post is visible only when every fact is exactly the good value.
 *
 * <p>{@code guest_post_state.visible} holds the POST-level answer (status, deleted, moderation, audience, media). The owner rules (suspended,
 * private, minor, switch, flagged) and the clock (scheduled, expired) are added by the views at read time, so they take effect on the next request.
 * A post that is hidden and was never projected writes nothing.</p>
 */
@Slf4j
@Service
public class GuestProjector {

    public enum Result { VISIBLE, HIDDEN, GONE }

    /** An owner who passes every owner rule: used to ask the post-level question alone. */
    private static final GuestRules.OwnerRow GOOD_OWNER = new GuestRules.OwnerRow(false, false, false, true, "adult", false, true);

    private final PostByIdRepository posts;
    private final PostCounterRepository counters;
    private final MediaAssetRepository assets;
    private final MediaVariantHydrator variants;
    private final MediaHoldService holds;
    private final MediaModerationStore mediaModeration;
    private final ObjectProvider<PostPublicationGate> gate;
    private final ObjectProvider<ReelMetaStore> reelMeta;
    private final NamedParameterJdbcTemplate jdbc;
    private final GuestProjectionStore store;

    public GuestProjector(PostByIdRepository posts, PostCounterRepository counters, MediaAssetRepository assets, MediaVariantHydrator variants,
                          MediaHoldService holds, MediaModerationStore mediaModeration, ObjectProvider<PostPublicationGate> gate,
                          ObjectProvider<ReelMetaStore> reelMeta, NamedParameterJdbcTemplate jdbc, GuestProjectionStore store) {
        this.posts = posts; this.counters = counters; this.assets = assets; this.variants = variants; this.holds = holds;
        this.mediaModeration = mediaModeration; this.gate = gate; this.reelMeta = reelMeta; this.jdbc = jdbc; this.store = store;
    }

    /** Re-reads one post and writes (or hides) its projection. Never throws: an error hides the post (fail closed). */
    public Result project(UUID postId) {
        try {
            return doProject(postId);
        } catch (Exception e) {
            log.warn("[GUEST] projection of a post failed, hiding it: {}", e.getClass().getSimpleName());
            try { store.hidePost(postId); } catch (Exception ignored) { /* nothing more to do */ }
            return Result.HIDDEN;
        }
    }

    private Result doProject(UUID postId) {
        PostByIdEntity p = posts.findById(postId).orElse(null);
        if (p == null || p.getAuthorId() == null) {
            store.hidePost(postId);
            return Result.GONE;
        }
        String type = p.getPostType() == null ? "" : p.getPostType().toUpperCase(Locale.ROOT);
        boolean reel = "REEL".equals(type);
        String kind = reel ? "REEL" : "POST";
        boolean projectable = !"STORY".equals(type);

        // media: every file final, not held, moderation approved; otherwise the whole post is "unknown" (hidden)
        List<GuestProjectionStore.Media> media = new ArrayList<>();
        boolean mediaClean = projectable && collectMedia(p, media);
        boolean waits = false;
        PostPublicationGate g = gate.getIfAvailable();
        if (g != null) waits = g.hasWaits(p.getId());
        boolean archived = false;
        if (reel) {
            ReelMetaStore m = reelMeta.getIfAvailable();
            if (m != null) archived = m.one(postId).map(ReelMetaStore.Meta::archived).orElse(false);
        }
        boolean hasContent = (p.getTextContent() != null && !p.getTextContent().isBlank()) || !media.isEmpty();
        boolean shapeOk = reel ? media.stream().anyMatch(x -> "video".equals(x.kind())) : hasContent;

        String status = p.getStatus() == null ? null : p.getStatus().toLowerCase(Locale.ROOT);
        boolean deleted = status != null && (status.equals("deleted") || status.equals("removed"));
        // text moderation v2: a LIMITED caption is hidden from guests exactly like a held one (the owner and signed-in viewers still see it)
        boolean limited = Boolean.TRUE.equals(p.getLimited());
        String moderation = mediaClean && !waits && !archived && shapeOk && !limited ? "clean" : "unknown";
        String vis = p.getVisibility() == null ? "" : p.getVisibility().toUpperCase(Locale.ROOT);
        String audience = switch (vis) {
            case "PUBLIC" -> "everyone";
            case "FOLLOWERS_ONLY", "FOLLOWERS" -> "followers";
            case "ONLY_ME" -> "private";
            default -> "unknown";
        };
        Instant created = p.getCreatedAt();
        Long publishedMs = created == null ? null : created.toEpochMilli();
        // age restriction: Nibras has no such flag on posts today, so it is explicitly false; the column and the view still enforce it
        GuestRules.ItemRow item = new GuestRules.ItemRow(reel ? "reel" : "post", status, moderation, audience, false, publishedMs, null, deleted, false);
        // the clock is the view's job (published_at <= now()): ask the question at the publish time so a scheduled post is not "hidden" here
        long asked = publishedMs == null ? System.currentTimeMillis() : publishedMs;
        boolean postLevel = GuestRules.itemGuestVisible(item, GOOD_OWNER, asked);

        boolean authorVisible = store.authorIsGuestVisible(p.getAuthorId());
        boolean known = store.exists(postId);
        if (!postLevel && !known) return Result.HIDDEN;               // a hidden post projects nothing
        if (!authorVisible && !known) return Result.HIDDEN;           // nor does a post of someone guests may not see

        PostCounterEntity c = counters.findById(postId).orElse(null);
        long likes = c == null || c.getReactionCount() == null ? 0 : c.getReactionCount();
        long comments = c == null || c.getCommentCount() == null ? 0 : c.getCommentCount();
        String[] lang = languageAndIndexed(postId, kind);
        // noindex: true when the post is not in the search index (unknown); the owner switch is applied by the view
        boolean noindex = lang[1] == null;
        String caption = GuestText.body(p.getTextContent(), 5000);
        store.save(new GuestProjectionStore.State(postId, p.getAuthorId(), kind, caption, lang[0], created, likes, comments, noindex, false,
                postLevel), postLevel ? media : List.of());
        return postLevel && authorVisible ? Result.VISIBLE : Result.HIDDEN;
    }

    /** {language or null, "y" when a search document exists else null} */
    private String[] languageAndIndexed(UUID postId, String kind) {
        List<String> r = jdbc.query("SELECT COALESCE(language, '') FROM search_documents WHERE content_type = :t AND content_id = :id",
                new MapSqlParameterSource().addValue("t", kind).addValue("id", postId), (rs, i) -> rs.getString(1));
        if (r.isEmpty()) return new String[]{null, null};
        String l = r.get(0);
        return new String[]{l.isBlank() ? null : l, "y"};
    }

    /** @return true when EVERY media entry is final, not held, approved and has a public URL */
    private boolean collectMedia(PostByIdEntity p, List<GuestProjectionStore.Media> out) {
        List<String> urls = p.getMediaUrls() == null ? List.of() : p.getMediaUrls();
        List<String> types = p.getMediaTypes() == null ? List.of() : p.getMediaTypes();
        List<String> ids = p.getMediaIds() == null ? List.of() : p.getMediaIds();
        if (urls.isEmpty()) return true;
        Set<UUID> assetIds = new java.util.LinkedHashSet<>();
        UUID[] assetOf = new UUID[urls.size()];
        for (int i = 0; i < urls.size(); i++) {
            UUID a = i < ids.size() ? MediaVariantHydrator.parseAssetId(ids.get(i)) : null;
            if (a == null) a = MediaHoldService.assetOfUrl(urls.get(i)).orElse(null);
            assetOf[i] = a;
            if (a != null) assetIds.add(a);
        }
        Map<UUID, MediaAsset> found = new HashMap<>();
        if (!assetIds.isEmpty()) assets.findAllById(assetIds).forEach(a -> found.put(a.getId(), a));
        Map<UUID, MediaVariantHydrator.VariantSet> sets = variants.load(assetIds);
        Map<UUID, MediaModerationStore.BlockInfo> modInfo = assetIds.isEmpty() ? Map.of() : mediaModeration.blockInfos(assetIds);

        boolean first = true;
        for (int i = 0; i < urls.size(); i++) {
            String type = i < types.size() && types.get(i) != null ? types.get(i).toUpperCase(Locale.ROOT) : "";
            String kind = switch (type) {
                case "IMAGE", "PHOTO" -> "image";
                case "VIDEO" -> "video";
                case "AUDIO" -> "audio";
                default -> null;
            };
            if (kind == null) return false;
            String url = urls.get(i), thumb = null, hls = null;
            Integer w = null, h = null, d = null;
            UUID a = assetOf[i];
            if (a != null) {
                MediaAsset asset = found.get(a);
                MediaVariantHydrator.VariantSet set = sets.get(a);
                if (asset == null || asset.getStatus() != MediaStatus.READY || set == null || set.hidden() || set.processing()) return false;
                if (holds.isAssetBlocked(a)) return false;
                MediaModerationStore.BlockInfo bi = modInfo.get(a);
                if (bi != null && !MediaModerationStore.APPROVED.equals(bi.state())) return false;
                Map<String, String> v = set.variants();
                String best = switch (kind) {
                    case "video" -> set.bestVideoUrl();
                    case "image" -> MediaVariants.primaryUrl(v);
                    default -> v.getOrDefault("original", MediaVariants.primaryUrl(v));
                };
                if (best != null) url = best;
                if ("video".equals(kind)) {
                    thumb = MediaVariants.thumbnailUrl(v);
                    if (thumb == null && first) thumb = p.getThumbnailUrl();
                    hls = set.hlsUrl();
                }
                w = set.width() != null ? set.width() : asset.getWidth();
                h = set.height() != null ? set.height() : asset.getHeight();
                d = set.durationMs() != null ? set.durationMs() : asset.getDurationMs();
            } else if ("video".equals(kind) && first) {
                thumb = p.getThumbnailUrl();
            }
            String pu = GuestUrls.publicUrl(url, ""), pt = GuestUrls.publicUrl(thumb, ""), ph = GuestUrls.publicUrl(hls, "");
            if (pu == null) return false;
            out.add(new GuestProjectionStore.Media(out.size(), kind, pu, w, h, d, pt, ph));
            if ("video".equals(kind)) first = false;
        }
        return true;
    }
}
