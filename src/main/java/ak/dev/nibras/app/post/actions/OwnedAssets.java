package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "A cover must be a picture the author owns" (docs/post-actions/PHASE0_REPORT.md, bug 4c).
 *
 * <p>A cover is accepted only when its URL is OURS and canonical, and what it points at is either one of the post's own pictures
 * or an approved IMAGE asset owned by the author. "Ours" means exactly one of:
 * <ul>
 *   <li>the proxy-relative path {@code /api/v1/media/(media|images)/<asset-id>/<file>};</li>
 *   <li>the same path (or the bucket key, in BUCKET mode) under the configured CDN base ({@code media.serving.cdn-base}),
 *       compared by scheme, host and port, never by a string that merely contains the base.</li>
 * </ul>
 * Anything else (a foreign host that merely embeds an owned asset id, a query string, a fragment, {@code ..}, user-info) is refused. The
 * value that is stored is always the canonical proxy-relative path, so the CDN rewrite and the moderation hold keep working.</p>
 */
@Component
@RequiredArgsConstructor
public class OwnedAssets {

    private static final String PROXY = "/api/v1/media/";
    private static final Pattern KEY = Pattern.compile(
            "^(?:media|images)/([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/[A-Za-z0-9._-]{1,120}$");

    private final MediaAssetRepository assets;
    private final MediaProperties mediaProps;
    @Autowired(required = false)
    private MediaHoldService holds;

    /** The canonical stored form of an acceptable cover URL, or empty when it must be refused. */
    public Optional<String> canonicalCover(String url, UUID authorId, PostByIdEntity post) {
        if (url == null || authorId == null) return Optional.empty();
        String key = keyOf(url.strip());
        if (key == null) return Optional.empty();
        Matcher m = KEY.matcher(key);
        if (!m.matches()) return Optional.empty();
        String canonical = PROXY + key;
        if (post != null) {
            if (canonical.equals(post.getThumbnailUrl())) return Optional.of(canonical);
            List<String> urls = post.getMediaUrls(), types = post.getMediaTypes();
            if (urls != null) {
                int i = urls.indexOf(canonical);
                // one of the post's own PICTURES (a video file is not a cover)
                if (i >= 0 && (types == null || i >= types.size() || !"VIDEO".equalsIgnoreCase(types.get(i)))) return Optional.of(canonical);
            }
        }
        UUID assetId = UUID.fromString(m.group(1));
        MediaAsset a = assets.findById(assetId).orElse(null);
        if (a == null || !authorId.equals(a.getOwnerId()) || a.getType() != MediaAssetType.IMAGE || a.getStatus() != MediaStatus.READY) {
            return Optional.empty();
        }
        if (holds != null && holds.isAssetBlocked(assetId)) return Optional.empty();       // held / rejected by moderation
        return Optional.of(canonical);
    }

    public boolean coverAllowed(String url, UUID authorId, PostByIdEntity post) {
        return canonicalCover(url, authorId, post).isPresent();
    }

    /** {@code media/<id>/<file>} out of a relative proxy path or an absolute URL on our CDN host; null for anything else. */
    String keyOf(String url) {
        if (url.isEmpty() || url.length() > 600 || url.chars().anyMatch(c -> c <= 32 || c == '\\' || c == '?' || c == '#' || c == '%')
                || url.contains("..")) {
            return null;
        }
        String afterScheme = url.startsWith("http://") ? url.substring(7) : url.startsWith("https://") ? url.substring(8) : url;
        if (afterScheme.contains("//")) return null;
        if (url.startsWith(PROXY)) return url.substring(PROXY.length());
        String base = mediaProps.getServing() == null ? null : mediaProps.getServing().getCdnBase();
        if (base == null || base.isBlank()) return null;
        try {
            URI u = URI.create(url), b = URI.create(base.strip());
            if (u.getScheme() == null || b.getScheme() == null || u.getHost() == null || b.getHost() == null || u.getRawUserInfo() != null) return null;
            if (!u.getScheme().equalsIgnoreCase(b.getScheme()) || !u.getHost().equalsIgnoreCase(b.getHost()) || port(u) != port(b)) return null;
            String basePath = b.getPath() == null ? "" : b.getPath().replaceAll("/+$", "");
            String path = u.getPath() == null ? "" : u.getPath();
            if (!path.startsWith(basePath + "/")) return null;
            String rest = path.substring(basePath.length());                  // starts with "/"
            if (rest.startsWith(PROXY)) return rest.substring(PROXY.length());   // PROXY mode: the app path is kept
            return rest.substring(1);                                         // BUCKET mode: {cdn}/{objectKey}
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int port(URI u) {
        if (u.getPort() >= 0) return u.getPort();
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }
}
