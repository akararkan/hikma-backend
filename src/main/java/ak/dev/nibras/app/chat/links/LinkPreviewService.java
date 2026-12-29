package ak.dev.nibras.app.chat.links;

import ak.dev.nibras.app.chat.attachments.ChatFeature;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.attachments.ChatMembershipGuard;
import ak.dev.nibras.app.chat.settings.ChatPreferencesService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Server-side link previews (spec §5). The SERVER fetches the page, never the client, so:
 * only http/https; the SSRF guard judges the URL, EVERY redirect target and the resolved addresses; the connection
 * goes to the vetted address; bounded redirects, bytes and time; only title / description / image are read; the
 * result is cached; nothing is previewed in a Message Request or for a user who switched previews off.
 *
 * <p>The URL itself is never written to a log (it may carry a token); only the outcome code is.</p>
 */
@Slf4j
@Service
public class LinkPreviewService {

    private static final String NONE = "-";

    private final ChatMediaProperties props;
    private final PageFetcher fetcher;
    private final UrlSafetyGuard guard;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final ChatMembershipGuard membership;
    private final ChatPreferencesService preferences;
    private final RateLimiter rateLimiter;

    @org.springframework.beans.factory.annotation.Autowired
    public LinkPreviewService(ChatMediaProperties props, PageFetcher fetcher, StringRedisTemplate redis, ObjectMapper json,
                              ChatMembershipGuard membership, ChatPreferencesService preferences, RateLimiter rateLimiter) {
        this(props, fetcher, new UrlSafetyGuard(UrlSafetyGuard.SYSTEM, new HashSet<>(props.getLinkPreview().getAllowedPorts())),
                redis, json, membership, preferences, rateLimiter);
    }

    LinkPreviewService(ChatMediaProperties props, PageFetcher fetcher, UrlSafetyGuard guard, StringRedisTemplate redis,
                       ObjectMapper json, ChatMembershipGuard membership, ChatPreferencesService preferences, RateLimiter rateLimiter) {
        this.props = props; this.fetcher = fetcher; this.guard = guard; this.redis = redis; this.json = json;
        this.membership = membership; this.preferences = preferences; this.rateLimiter = rateLimiter;
    }

    /** @return the preview, or empty when there is nothing to show (or the URL is not safe to fetch). */
    public Optional<LinkPreview> preview(UUID userId, UUID conversationId, String rawUrl) {
        ChatFeature.LINK_PREVIEWS.require(props);
        ChatMediaProperties.LinkPreview cfg = props.getLinkPreview();
        rateLimiter.check("chat-link-preview", userId, cfg.getPreviewsPerMinutePerUser(), Duration.ofMinutes(1));

        ChatMembershipGuard.Access access = membership.requireViewer(conversationId, userId);
        if (!preferences.preferences(userId).linkPreviews()) return Optional.empty();
        // A stranger's Message Request: no previews (§4.4 rule 7 / §5) — they would make us fetch what a stranger chose.
        if (membership.requireSender(conversationId, userId).inMessageRequest()) return Optional.empty();

        UrlSafetyGuard.Verdict first = guard.check(rawUrl);
        if (!first.allowed()) {
            log.debug("[CHAT-LINK] refused ({})", first.reason());
            return Optional.empty();
        }
        String cacheKey = "chat:linkpreview:" + sha256(first.uri().toString());
        String cached = redis.opsForValue().get(cacheKey);
        if (cached != null) return NONE.equals(cached) ? Optional.empty() : read(cached);

        Optional<LinkPreview> fresh = fetch(first);
        try {
            redis.opsForValue().set(cacheKey, fresh.map(this::write).orElse(NONE),
                    Duration.ofSeconds(fresh.isPresent() ? cfg.getCacheTtlSeconds() : cfg.getNegativeCacheSeconds()));
        } catch (RuntimeException e) {
            log.debug("[CHAT-LINK] cache write skipped");
        }
        return fresh;
    }

    private Optional<LinkPreview> fetch(UrlSafetyGuard.Verdict first) {
        ChatMediaProperties.LinkPreview cfg = props.getLinkPreview();
        UrlSafetyGuard.Verdict v = first;
        try {
            for (int hop = 0; hop <= cfg.getMaxRedirects(); hop++) {
                PageFetcher.Page page = fetcher.fetch(v.uri(), v.address());
                if (page.status() >= 300 && page.status() < 400 && page.location() != null) {
                    URI next = v.uri().resolve(page.location().trim());
                    v = guard.check(next);                         // every hop is judged again, resolved again
                    if (!v.allowed()) return Optional.empty();
                    continue;
                }
                if (page.status() != 200 || !isHtml(page.contentType())) return Optional.empty();
                String html = new String(page.body(), charsetOf(page.contentType()));
                LinkPreview p = LinkPreviewParser.parse(html, v.uri());
                return p.empty() ? Optional.empty() : Optional.of(p);
            }
            return Optional.empty();                               // too many redirects
        } catch (java.io.IOException | RuntimeException e) {
            return Optional.empty();                               // a slow or broken site is simply "no preview"
        }
    }

    private static boolean isHtml(String ct) {
        if (ct == null) return false;
        String t = ct.toLowerCase(Locale.ROOT);
        return t.startsWith("text/html") || t.startsWith("application/xhtml+xml");
    }

    private static Charset charsetOf(String ct) {
        if (ct != null) {
            int i = ct.toLowerCase(Locale.ROOT).indexOf("charset=");
            if (i >= 0) {
                String name = ct.substring(i + 8).replace("\"", "").split(";")[0].trim();
                try { return Charset.forName(name); } catch (RuntimeException ignored) { /* fall through */ }
            }
        }
        return StandardCharsets.UTF_8;
    }

    private String write(LinkPreview p) {
        try { return json.writeValueAsString(p); } catch (Exception e) { return NONE; }
    }

    private Optional<LinkPreview> read(String s) {
        try { return Optional.of(json.readValue(s, LinkPreview.class)); } catch (Exception e) { return Optional.empty(); }
    }

    private static String sha256(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    static AppException disabled() { return new AppException("Link previews are off.", HttpStatus.NOT_FOUND, ChatFeature.CODE, Map.of()); }
}
