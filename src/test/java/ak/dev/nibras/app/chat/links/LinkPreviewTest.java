package ak.dev.nibras.app.chat.links;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.attachments.ChatMembershipGuard;
import ak.dev.nibras.app.chat.settings.ChatPreferences;
import ak.dev.nibras.app.chat.settings.ChatPreferencesService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LinkPreviewTest {

    // ── parser ──────────────────────────────────────────────────────────────

    @Test void parserPrefersOpenGraphAndResolvesRelativeImages() {
        String html = "<html><head><title>Plain</title><meta property=\"og:title\" content=\"Hello &amp; welcome\">"
                + "<meta property='og:description' content='A &quot;nice&quot; page'><meta property=\"og:image\" content=\"/img/cover.png\">"
                + "<meta property=\"og:site_name\" content=\"Example\"></head><body><script>alert(1)</script></body></html>";
        LinkPreview p = LinkPreviewParser.parse(html, URI.create("https://example.org/a/b"));
        assertThat(p.title()).isEqualTo("Hello & welcome");
        assertThat(p.description()).isEqualTo("A \"nice\" page");
        assertThat(p.imageUrl()).isEqualTo("https://example.org/img/cover.png");
        assertThat(p.siteName()).isEqualTo("Example");
    }

    @Test void parserFallsBackToTitleAndMetaDescription() {
        LinkPreview p = LinkPreviewParser.parse("<head><title> My  page </title><meta name=\"description\" content=\"desc\"></head>", URI.create("http://a.b/"));
        assertThat(p.title()).isEqualTo("My page");
        assertThat(p.description()).isEqualTo("desc");
        assertThat(p.imageUrl()).isNull();
    }

    @Test void parserNeverKeepsScriptsTagsOrHiddenCharactersAndOnlyHttpImages() {
        String html = "<meta property=\"og:title\" content=\"<b>Hi</b>‮ there\"><meta property=\"og:image\" content=\"javascript:alert(1)\">"
                + "<meta property=\"og:description\" content=\"&#x41;&#66;C\">";
        LinkPreview p = LinkPreviewParser.parse(html, URI.create("http://a.b/"));
        assertThat(p.title()).isEqualTo("Hi there");
        assertThat(p.imageUrl()).isNull();
        assertThat(p.description()).isEqualTo("ABC");
    }

    @Test void parserCapsLengthsAndReadsKurdishAndArabicText() {
        String html = "<meta property=\"og:title\" content=\"" + "ڕ".repeat(500) + "\"><meta property=\"og:description\" content=\"سڵاو لە نبراس\">";
        LinkPreview p = LinkPreviewParser.parse(html, URI.create("http://a.b/"));
        assertThat(p.title().codePointCount(0, p.title().length())).isEqualTo(200);
        assertThat(p.description()).isEqualTo("سڵاو لە نبراس");
    }

    // ── fetcher response parsing ────────────────────────────────────────────

    @Test void fetcherParsesPlainAndChunkedResponsesAndCapsTheBody() throws IOException {
        byte[] plain = ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n\r\n<title>x</title>").getBytes(StandardCharsets.ISO_8859_1);
        PageFetcher.Page p = SocketPageFetcher.read(new ByteArrayInputStream(plain), 1000);
        assertThat(p.status()).isEqualTo(200);
        assertThat(new String(p.body())).isEqualTo("<title>x</title>");

        byte[] chunked = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: text/html\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1);
        assertThat(new String(SocketPageFetcher.read(new ByteArrayInputStream(chunked), 1000).body())).isEqualTo("hello world");

        byte[] big = ("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\n\r\n" + "a".repeat(5000)).getBytes(StandardCharsets.ISO_8859_1);
        assertThat(SocketPageFetcher.read(new ByteArrayInputStream(big), 100).body()).hasSize(100);

        PageFetcher.Page redirect = SocketPageFetcher.read(new ByteArrayInputStream("HTTP/1.1 302 Found\r\nLocation: http://x/y\r\n\r\n".getBytes()), 100);
        assertThat(redirect.status()).isEqualTo(302);
        assertThat(redirect.location()).isEqualTo("http://x/y");
    }

    @Test void fetcherRefusesMalformedOrOversizedHeaders() {
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> SocketPageFetcher.read(new ByteArrayInputStream("garbage\r\n\r\n".getBytes()), 100));
        byte[] huge = ("HTTP/1.1 200 OK\r\nX: " + "a".repeat(20_000) + "\r\n\r\n").getBytes();
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> SocketPageFetcher.read(new ByteArrayInputStream(huge), 100));
    }

    @Test void theRealSocketFetcherTalksToALocalServerAndConnectsToTheVettedAddress() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Thread t = new Thread(() -> {
                try (Socket s = server.accept()) {
                    s.getInputStream().read(new byte[2048]);
                    s.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nConnection: close\r\n\r\n<meta property=\"og:title\" content=\"Local\">").getBytes());
                } catch (IOException ignored) { /* test ends */ }
            });
            t.setDaemon(true);
            t.start();
            ChatMediaProperties props = new ChatMediaProperties();
            // the host name is NOT resolvable on purpose: the fetcher must use the vetted address handed to it
            PageFetcher.Page p = new SocketPageFetcher(props).fetch(URI.create("http://never-resolved.invalid:" + server.getLocalPort() + "/"), InetAddress.getByName("127.0.0.1"));
            assertThat(p.status()).isEqualTo(200);
            assertThat(new String(p.body())).contains("Local");
        }
    }

    // ── service: redirects, rebinding, caching, privacy ─────────────────────

    ChatMediaProperties props;
    StringRedisTemplate redis;
    Map<String, String> cache;
    ChatMembershipGuard membership;
    ChatPreferencesService prefs;
    final UUID user = UUID.randomUUID();
    final UUID convo = UUID.randomUUID();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        props = new ChatMediaProperties();
        cache = new HashMap<>();
        redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> cache.get(i.getArgument(0)));
        org.mockito.Mockito.doAnswer(i -> { cache.put(i.getArgument(0), i.getArgument(1)); return null; })
                .when(ops).set(anyString(), anyString(), any(java.time.Duration.class));
        membership = mock(ChatMembershipGuard.class);
        when(membership.requireViewer(convo, user)).thenReturn(new ChatMembershipGuard.Access(null, null, null, null));
        when(membership.requireSender(convo, user)).thenReturn(new ChatMembershipGuard.Access(null, null, ak.dev.nibras.app.chat.enums.SendDecision.ALLOW, null));
        prefs = mock(ChatPreferencesService.class);
        when(prefs.preferences(user)).thenReturn(ChatPreferences.defaults());
    }

    private LinkPreviewService service(PageFetcher fetcher, Map<String, List<String>> dns) {
        UrlSafetyGuard g = new UrlSafetyGuard(host -> {
            List<String> a = dns.get(host);
            if (a == null) throw new java.net.UnknownHostException(host);
            List<InetAddress> out = new ArrayList<>();
            for (String s : a) out.add(InetAddress.getByAddress(host, ipBytes(s)));
            return out;
        }, Set.of(80, 443));
        return new LinkPreviewService(props, fetcher, g, redis, new ObjectMapper(), membership, prefs, mock(RateLimiter.class));
    }

    private static byte[] ipBytes(String s) { String[] p = s.split("\\."); byte[] b = new byte[4]; for (int i = 0; i < 4; i++) b[i] = (byte) Integer.parseInt(p[i]); return b; }

    private static PageFetcher.Page html(String body) { return new PageFetcher.Page(200, null, "text/html; charset=utf-8", body.getBytes(StandardCharsets.UTF_8)); }

    @Test void aPublicPageGivesAPreviewAndIsCached() {
        List<String> fetched = new ArrayList<>();
        LinkPreviewService s = service((uri, addr) -> { fetched.add(addr.getHostAddress()); return html("<meta property=\"og:title\" content=\"Hi\">"); }, Map.of("ok.example", List.of("93.184.216.34")));
        assertThat(s.preview(user, convo, "https://ok.example/a").map(LinkPreview::title)).contains("Hi");
        assertThat(s.preview(user, convo, "https://ok.example/a").map(LinkPreview::title)).contains("Hi");
        assertThat(fetched).containsExactly("93.184.216.34");              // second call came from the cache
    }

    @Test void aRedirectToAnInternalAddressIsNeverFetched() {
        List<String> fetched = new ArrayList<>();
        PageFetcher f = (uri, addr) -> {
            fetched.add(uri.getHost());
            return uri.getHost().equals("start.example") ? new PageFetcher.Page(302, "http://169.254.169.254/latest/meta-data/", null, new byte[0]) : html("<title>SECRET</title>");
        };
        LinkPreviewService s = service(f, Map.of("start.example", List.of("93.184.216.34"), "169.254.169.254", List.of("169.254.169.254")));
        assertThat(s.preview(user, convo, "http://start.example/")).isEmpty();
        assertThat(fetched).containsExactly("start.example");              // the metadata address was never contacted
    }

    @Test void aRedirectToANameThatResolvesInternallyIsRefused() {
        PageFetcher f = (uri, addr) -> uri.getHost().equals("start.example")
                ? new PageFetcher.Page(301, "http://sneaky.example/", null, new byte[0]) : html("<title>X</title>");
        LinkPreviewService s = service(f, Map.of("start.example", List.of("93.184.216.34"), "sneaky.example", List.of("10.0.0.7")));
        assertThat(s.preview(user, convo, "http://start.example/")).isEmpty();
    }

    @Test void tooManyRedirectsGiveNoPreview() {
        PageFetcher f = (uri, addr) -> new PageFetcher.Page(302, "http://loop.example/next", null, new byte[0]);
        LinkPreviewService s = service(f, Map.of("loop.example", List.of("93.184.216.34")));
        assertThat(s.preview(user, convo, "http://loop.example/")).isEmpty();
    }

    @Test void nonHtmlAndErrorStatusesGiveNoPreview() {
        LinkPreviewService s1 = service((u, a) -> new PageFetcher.Page(200, null, "application/pdf", "x".getBytes()), Map.of("a.example", List.of("93.184.216.34")));
        assertThat(s1.preview(user, convo, "http://a.example/")).isEmpty();
        LinkPreviewService s2 = service((u, a) -> new PageFetcher.Page(404, null, "text/html", "<title>x</title>".getBytes()), Map.of("b.example", List.of("93.184.216.34")));
        assertThat(s2.preview(user, convo, "http://b.example/")).isEmpty();
    }

    @Test void aFailingSiteGivesNoPreviewAndNoException() {
        LinkPreviewService s = service((u, a) -> { throw new IOException("timeout"); }, Map.of("slow.example", List.of("93.184.216.34")));
        assertThat(s.preview(user, convo, "http://slow.example/")).isEmpty();
    }

    @Test void noPreviewWhenTheUserTurnedLinkPreviewsOff() {
        when(prefs.preferences(user)).thenReturn(ChatPreferences.defaults().with(null, null, false, null, null));
        List<String> fetched = new ArrayList<>();
        LinkPreviewService s = service((u, a) -> { fetched.add("x"); return html("<title>x</title>"); }, Map.of("ok.example", List.of("93.184.216.34")));
        assertThat(s.preview(user, convo, "http://ok.example/")).isEmpty();
        assertThat(fetched).isEmpty();
    }

    @Test void noPreviewInAMessageRequestFromAStranger() {
        when(membership.requireSender(convo, user)).thenReturn(new ChatMembershipGuard.Access(null, null, ak.dev.nibras.app.chat.enums.SendDecision.ROUTE_TO_REQUEST, null));
        List<String> fetched = new ArrayList<>();
        LinkPreviewService s = service((u, a) -> { fetched.add("x"); return html("<title>x</title>"); }, Map.of("ok.example", List.of("93.184.216.34")));
        assertThat(s.preview(user, convo, "http://ok.example/")).isEmpty();
        assertThat(fetched).isEmpty();
    }

    @Test void theFeatureFlagTurnsItOffWith404() {
        props.getFlags().setLinkPreviews(false);
        LinkPreviewService s = service((u, a) -> html("<title>x</title>"), Map.of("ok.example", List.of("93.184.216.34")));
        org.junit.jupiter.api.Assertions.assertThrows(ak.dev.nibras.app.common.exception.AppException.class, () -> s.preview(user, convo, "http://ok.example/"));
    }
}
