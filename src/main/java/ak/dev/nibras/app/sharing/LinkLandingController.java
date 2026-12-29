package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.notify.NotificationFeatureGuard;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.share.FrontendUrlResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Public web side of short links (brief §12; contract §7): server-rendered landing pages with Open Graph / Twitter
 * tags, the 1200×630 preview image, and the two platform verification files. Everything here fails CLOSED: an item that
 * is not public, approved and visible to an anonymous crawler yields the generic brand card and {@code noindex}.
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class LinkLandingController {

    private static final String CSP = "default-src 'none'; img-src https: http:; style-src 'unsafe-inline'";

    private final ShareLinkService links;
    private final ShareableContentService content;
    private final ShareProperties props;
    private final FrontendUrlResolver frontend;
    private final NotificationFeatureGuard guard;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
    /** Tiny LRU of rendered previews (key = token/username + media url). Bounded so it can never grow without limit. */
    private final Map<String, byte[]> cache = java.util.Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, byte[]> e) { return size() > 200; }
    });

    // ── landing pages ───────────────────────────────────────────────────────

    @GetMapping(value = {"/p/{token}", "/r/{token}"}, produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> tokenPage(@PathVariable String token) {
        if (!guard.linkPagesEnabled()) return notAvailable(HttpStatus.NOT_FOUND);
        var link = links.findByToken(token).orElse(null);
        if (link == null) return notAvailable(HttpStatus.NOT_FOUND);
        if (link.revoked()) return notAvailable(HttpStatus.GONE);
        ShareableContent c = content.resolve(link.type(), link.contentId(), null);      // anonymous: exactly what a crawler may see
        if (!c.found() || !c.approved() || c.unavailable() != null) return notAvailable(HttpStatus.NOT_FOUND);
        if (!c.publicToAnyone()) return genericCard(token);                             // exists but is not public: no title, no image, no author
        boolean reel = link.type() == ShareContentType.REEL;
        String url = links.urlOf(link);
        String title = (c.authorFullName() == null || c.authorFullName().isBlank() ? "@" + c.authorUsername() : c.authorFullName()) + " on Nibras";
        String desc = c.caption() == null || c.caption().isBlank() ? (reel ? "Watch this reel on Nibras." : "See this post on Nibras.") : c.caption();
        String image = props.base() + "/share-preview/" + token + ".png";
        String appUrl = props.getAppScheme() + "://" + (reel ? "reels/" : "posts/") + c.id();
        String web = webBase() + (reel ? "/reels/" : "/posts/") + c.id();
        return html(HttpStatus.OK, page(title, desc, url, image, reel ? "video.other" : "article", appUrl, web, true,
                "Preview of " + (reel ? "a reel" : "a post") + " by " + title.replace(" on Nibras", "")), true);
    }

    @GetMapping(value = "/u/{username}", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> profilePage(@PathVariable String username) {
        if (!guard.linkPagesEnabled()) return notAvailable(HttpStatus.NOT_FOUND);
        ShareableContent c = content.resolve(ShareContentType.PROFILE, username, null);
        if (!c.found()) return notAvailable(HttpStatus.NOT_FOUND);
        if (!c.publicToAnyone()) return genericCard(username);
        String name = c.authorFullName() == null || c.authorFullName().isBlank() ? "@" + c.authorUsername() : c.authorFullName() + " (@" + c.authorUsername() + ")";
        String url = links.profileUrl(c.authorUsername());
        return html(HttpStatus.OK, page(name + " on Nibras", "Follow " + name + " on Nibras.", url,
                props.base() + "/share-preview/u/" + c.authorUsername() + ".png", "profile",
                props.getAppScheme() + "://users/" + c.id(), webBase() + "/users/" + c.id(), true, "Profile card"), true);
    }

    // ── preview images ──────────────────────────────────────────────────────

    @GetMapping(value = "/share-preview/{file:[A-Za-z0-9]{6,16}}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> tokenPreview(@PathVariable String file) {
        var link = links.findByToken(file).orElse(null);
        if (link == null || link.revoked() || !guard.linkPagesEnabled()) return image(SharePreviewImage.brandCard(), false);
        ShareableContent c = content.resolve(link.type(), link.contentId(), null);
        boolean publicSafe = c.found() && c.approved() && c.unavailable() == null && c.publicToAnyone();
        if (!publicSafe) return image(SharePreviewImage.brandCard(), false);
        return image(rendered(file + ":" + c.thumbnailUrl(), c.thumbnailUrl(), link.type() == ShareContentType.REEL), true);
    }

    @GetMapping(value = "/share-preview/u/{username}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> profilePreview(@PathVariable String username) {
        ShareableContent c = content.resolve(ShareContentType.PROFILE, username, null);
        if (!c.found() || !c.publicToAnyone() || !guard.linkPagesEnabled()) return image(SharePreviewImage.brandCard(), false);
        return image(rendered("u:" + username + ":" + c.thumbnailUrl(), c.thumbnailUrl(), false), true);
    }

    private byte[] rendered(String key, String mediaUrl, boolean playMark) {
        byte[] hit = cache.get(key);
        if (hit != null) return hit;
        BufferedImage media = fetch(mediaUrl);
        byte[] png = SharePreviewImage.render(media, playMark);
        cache.put(key, png);
        return png;
    }

    /** Fetch an APPROVED derivative (the URL comes from our own database). Short timeouts, no redirects, ≤ 8 MB. */
    private BufferedImage fetch(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            String abs = url.startsWith("http") ? url : internalBase() + (url.startsWith("/") ? url : "/" + url);
            if (!abs.startsWith("http://") && !abs.startsWith("https://")) return null;
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(URI.create(abs)).timeout(Duration.ofSeconds(4)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200 || r.body().length > 8 * 1024 * 1024) return null;
            return ImageIO.read(new ByteArrayInputStream(r.body()));
        } catch (Exception e) {
            log.debug("[LINKS] preview media unavailable: {}", e.toString());
            return null;
        }
    }

    // ── platform verification files ─────────────────────────────────────────

    @GetMapping(value = "/.well-known/assetlinks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<List<Map<String, Object>>> assetLinks() {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("namespace", "android_app");
        target.put("package_name", props.getAndroid().getPackageName());
        target.put("sha256_cert_fingerprints", props.getAndroid().getSha256());
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("relation", List.of("delegate_permission/common.handle_all_urls"));
        entry.put("target", target);
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic()).body(List.of(entry));
    }

    /**
     * The web routes the app opens (universal links). Public pages only: never an account-only route (settings, messages, notifications,
     * create, activity, saved ...). Guest mode Phase 7 added reels, tags, posts and the four information pages.
     */
    public static final List<String> UNIVERSAL_LINK_PATHS = List.of(
            "/reels/*", "/p/*", "/r/*", "/u/*", "/tags/*", "/posts/*", "/about", "/help", "/terms", "/privacy");

    /** No file extension, JSON content type, no redirect, far under 128 KB (brief §12.3). */
    @GetMapping(value = "/.well-known/apple-app-site-association", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, Object>> aasa() {
        String appId = props.getIos().getTeamId() + "." + props.getIos().getBundleId();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("appIDs", List.of(appId));
        detail.put("components", UNIVERSAL_LINK_PATHS.stream().map(p -> Map.of("/", p)).toList());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("applinks", Map.of("details", List.of(detail)));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic()).body(out);
    }

    // ── html ────────────────────────────────────────────────────────────────

    private String webBase() {
        String f = frontend.resolve();
        return f == null || f.isBlank() ? props.base() : f;
    }

    private String internalBase() { return "http://localhost:" + System.getProperty("server.port", "8080"); }

    private ResponseEntity<byte[]> image(byte[] png, boolean publicContent) {
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG)
                .cacheControl(publicContent ? CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic() : CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(png);
    }

    private ResponseEntity<String> html(HttpStatus status, String body, boolean cacheable) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML)
                .cacheControl(cacheable ? CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic() : CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").header("Content-Security-Policy", CSP).body(body);
    }

    ResponseEntity<String> notAvailable(HttpStatus status) {
        return html(status, shell("Nibras", "<meta name=\"robots\" content=\"noindex\">",
                "<h1>This content isn't available</h1><p>It may have been removed, or it isn't public.</p>" + stores(), "en"), false);
    }

    ResponseEntity<String> genericCard(String ignored) {
        String img = props.base() + "/share-preview/brand.png";
        return html(HttpStatus.OK, shell("Nibras", "<meta name=\"robots\" content=\"noindex\">"
                + meta("og:title", "Nibras") + meta("og:description", "Sign in to see this on Nibras.") + meta("og:image", img)
                + meta("og:image:width", "1200") + meta("og:image:height", "630") + meta("og:image:alt", "Nibras")
                + "<meta name=\"twitter:card\" content=\"summary_large_image\">\n",
                "<h1>Nibras</h1><p>Sign in to see this content.</p>" + stores(), "en"), false);
    }

    @GetMapping(value = "/share-preview/brand.png", produces = MediaType.IMAGE_PNG_VALUE)
    public ResponseEntity<byte[]> brandPng() { return image(SharePreviewImage.brandCard(), true); }

    private String stores() {
        return "<p><a class=\"btn alt\" href=\"" + esc(props.getStore().getAndroid()) + "\">Google Play</a> "
                + "<a class=\"btn alt\" href=\"" + esc(props.getStore().getIos()) + "\">App Store</a></p>";
    }

    private String page(String title, String desc, String canonical, String image, String ogType, String appUrl, String webUrl,
                        boolean index, String imageAlt) {
        StringBuilder head = new StringBuilder();
        head.append("<link rel=\"canonical\" href=\"").append(esc(canonical)).append("\">\n");
        if (!index) head.append("<meta name=\"robots\" content=\"noindex\">\n");
        head.append(meta("og:type", ogType)).append(meta("og:site_name", "Nibras")).append(meta("og:title", title))
                .append(meta("og:description", desc)).append(meta("og:url", canonical)).append(meta("og:image", image))
                .append(meta("og:image:width", "1200")).append(meta("og:image:height", "630")).append(meta("og:image:alt", imageAlt))
                .append("<meta name=\"twitter:card\" content=\"summary_large_image\">\n")
                .append("<meta name=\"twitter:title\" content=\"").append(esc(title)).append("\">\n")
                .append("<meta name=\"twitter:description\" content=\"").append(esc(desc)).append("\">\n")
                .append("<meta name=\"twitter:image\" content=\"").append(esc(image)).append("\">\n");
        String body = "<p class=\"cap\" dir=\"auto\">" + esc(desc) + "</p>"
                + "<p><a class=\"btn\" href=\"" + esc(appUrl) + "\">Open in app</a> <a class=\"btn alt\" href=\"" + esc(webUrl) + "\">View on the web</a></p>"
                + stores();
        return shell(title, head.toString(), "<h1 dir=\"auto\">" + esc(title) + "</h1>" + body, "en");
    }

    private static String shell(String title, String head, String body, String lang) {
        return "<!doctype html><html lang=\"" + lang + "\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>" + esc(title) + "</title>\n" + head
                + "<style>" + CSS + "</style></head><body><main>" + body + "</main></body></html>";
    }

    private static final String CSS = "body{margin:0;font-family:system-ui,sans-serif;background:#0A121C;color:#E8EDF3;display:flex;"
            + "min-height:100vh;align-items:center;justify-content:center}main{max-width:32rem;padding:2rem;text-align:center}"
            + "h1{font-size:1.4rem}.cap{color:#A9B8C8;white-space:pre-line}.btn{display:inline-block;margin:.4rem;padding:.6rem 1.1rem;"
            + "border-radius:999px;background:#002147;color:#fff;text-decoration:none;border:1px solid #1F4E7E}.alt{background:transparent}";

    private static String meta(String property, String value) {
        return "<meta property=\"" + esc(property) + "\" content=\"" + esc(value) + "\">\n";
    }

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
                default -> b.append(c);
            }
        }
        return b.toString();
    }
}
