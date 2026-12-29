package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.ReelStore;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The public share page {@code /reels/{id}} (also {@code /r/reel/{id}}), spec §7.2: a tiny HTML page whose Open Graph
 * and Twitter tags give chat apps a rich preview, with "Open in app" (deep link) and "Watch on the web" links.
 *
 * <p><b>Only public, approved, live reels get a preview.</b> Anything else — deleted, held, rejected, followers-only,
 * archived, a suspended or deleted author, media still in moderation — gets the same neutral "This reel isn't
 * available" page with no title, caption, image or author, so a link can never leak what it points to.</p>
 */
@RestController
public class ReelSharePageController {

    private final PostByIdRepository posts;
    private final ReelMetaStore meta;
    private final ReelViewerProperties props;
    private final ObjectProvider<ReelStore> reelStore;
    private final ObjectProvider<MediaHoldService> holds;

    /** Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §2): the anonymous share page never previews their reels. */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts = ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    public ReelSharePageController(PostByIdRepository posts, ReelMetaStore meta, ReelViewerProperties props,
                                   ObjectProvider<ReelStore> reelStore, ObjectProvider<MediaHoldService> holds) {
        this.posts = posts; this.meta = meta; this.props = props; this.reelStore = reelStore; this.holds = holds;
    }

    public record Preview(UUID id, String handle, String caption, String posterUrl) { }

    @GetMapping(value = {"/reels/{id}", "/r/reel/{id}"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page(@PathVariable String id) {
        UUID reelId;
        try { reelId = UUID.fromString(id); } catch (IllegalArgumentException e) { return unavailable(); }
        Preview p = publicPreview(reelId);
        if (p == null) return unavailable();
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(60)).cachePublic())     // short: a deleted reel's preview must not outlive its delete by long
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "default-src 'none'; img-src https: http:; style-src 'unsafe-inline'")
                .body(render(p));
    }

    /** The preview, or {@code null} when the reel must not be previewed publicly. */
    public Preview publicPreview(UUID reelId) {
        PostByIdEntity post;
        try { post = posts.findById(reelId).orElse(null); } catch (Exception e) { return null; }
        if (post == null || !"REEL".equalsIgnoreCase(post.getPostType())) return null;
        if (post.getStatus() != null && !"PUBLISHED".equalsIgnoreCase(post.getStatus())) return null;
        if (!"PUBLIC".equalsIgnoreCase(post.getVisibility() == null ? "PUBLIC" : post.getVisibility())) return null;
        ReelMetaStore.Meta m = meta.one(reelId).orElse(null);
        if (m != null && (m.archived() || !m.shareAllowed())) return null;
        ReelMetaStore.Person author = meta.people(List.of(post.getAuthorId())).get(post.getAuthorId());
        if (author == null || !author.active() || author.locked()) return null;
        try { if (privateAccounts.isPrivate(post.getAuthorId())) return null; } catch (Exception e) { return null; }   // fail closed
        ReelStore rs = reelStore.getIfAvailable();
        if (rs != null) {
            try {
                ReelStore.PoolRow pool = rs.pools(List.of(reelId)).get(reelId);
                if (pool != null && pool.held()) return null;
            } catch (Exception ignored) { /* no pool data: not held */ }
        }
        MediaHoldService h = holds.getIfAvailable();
        UUID asset = ReelItemEnricher.firstVideoAsset(post);
        if (h != null && asset != null) {
            try { if (h.isAssetBlocked(asset)) return null; } catch (Exception e) { return null; }   // fail closed
        }
        String caption = post.getTextContent();
        if (caption != null && caption.length() > 200) caption = caption.substring(0, 200) + "…";
        String poster = m != null && m.coverUrl() != null ? m.coverUrl() : post.getThumbnailUrl();
        return new Preview(reelId, author.handle(), caption, poster);
    }

    private ResponseEntity<String> unavailable() {
        String html = """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <meta name="robots" content="noindex">
                <title>Nibras</title>
                <style>%s</style></head><body><main><h1>This reel isn't available</h1>
                <p>It may have been removed, or it isn't public.</p></main></body></html>
                """.formatted(CSS);
        return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_HTML)
                .cacheControl(CacheControl.noStore()).header("X-Content-Type-Options", "nosniff").body(html);
    }

    String render(Preview p) {
        String base = trim(props.getPublicBaseUrl());
        String url = base + "/reels/" + p.id();
        String web = trim(props.getWebAppUrl()) + "/reels/" + p.id();
        String app = props.getAppScheme() + "://reels/" + p.id();
        String title = p.handle() == null ? "Reel on Nibras" : "@" + p.handle() + " on Nibras";
        String desc = p.caption() == null || p.caption().isBlank() ? "Watch this reel on Nibras." : p.caption();
        StringBuilder og = new StringBuilder();
        og.append(meta("og:type", "video.other")).append(meta("og:site_name", "Nibras"))
          .append(meta("og:title", title)).append(meta("og:description", desc)).append(meta("og:url", url));
        og.append("<meta name=\"twitter:card\" content=\"").append(esc(p.posterUrl() == null ? "summary" : "summary_large_image")).append("\">\n")
          .append("<meta name=\"twitter:title\" content=\"").append(esc(title)).append("\">\n")
          .append("<meta name=\"twitter:description\" content=\"").append(esc(desc)).append("\">\n");
        if (p.posterUrl() != null && p.posterUrl().startsWith("http")) {
            og.append(meta("og:image", p.posterUrl()))
              .append("<meta name=\"twitter:image\" content=\"").append(esc(p.posterUrl())).append("\">\n");
        }
        return """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>%s</title>
                <link rel="canonical" href="%s">
                %s<style>%s</style></head><body><main>
                <p class="by"><bdi dir="ltr">%s</bdi></p>
                <p class="cap" dir="auto">%s</p>
                <p><a class="btn" href="%s">Open in the app</a> <a class="btn alt" href="%s">Watch on the web</a></p>
                </main></body></html>
                """.formatted(esc(title), esc(url), og, CSS, esc(p.handle() == null ? "" : "@" + p.handle()),
                esc(desc), esc(app), esc(web));
    }

    /** Oxford-blue brand plate; no yellow anywhere. */
    private static final String CSS = "body{margin:0;font-family:system-ui,sans-serif;background:#0A121C;color:#E8EDF3;"
            + "display:flex;min-height:100vh;align-items:center;justify-content:center}main{max-width:32rem;padding:2rem;"
            + "text-align:center}.by{font-weight:600}.cap{color:#A9B8C8;white-space:pre-line}.btn{display:inline-block;"
            + "margin:.4rem;padding:.6rem 1.1rem;border-radius:999px;background:#1F4E7E;color:#fff;text-decoration:none}"
            + ".alt{background:transparent;border:1px solid #3D5677}";

    private static String meta(String property, String content) {
        return "<meta property=\"" + esc(property) + "\" content=\"" + esc(content) + "\">\n";
    }

    private static String trim(String s) { return s == null ? "" : s.replaceAll("/+$", ""); }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> {
                    // hidden direction controls never reach the page
                    if ((c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069)) continue;
                    b.append(c);
                }
            }
        }
        return b.toString();
    }

    /** For tests. */
    static Map<String, String> sampleConfig(ReelViewerProperties p) {
        return Map.of("base", p.getPublicBaseUrl(), "web", p.getWebAppUrl(), "scheme", p.getAppScheme());
    }
}
