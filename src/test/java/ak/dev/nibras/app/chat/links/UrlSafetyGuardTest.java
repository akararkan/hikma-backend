package ak.dev.nibras.app.chat.links;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class UrlSafetyGuardTest {

    private static InetAddress ip(String s) { try { return InetAddress.getByName(s); } catch (UnknownHostException e) { throw new IllegalStateException(e); } }

    private static UrlSafetyGuard guard(Map<String, List<String>> dns) {
        return new UrlSafetyGuard(host -> {
            List<String> a = dns.get(host);
            if (a == null) throw new UnknownHostException(host);
            return a.stream().map(UrlSafetyGuardTest::ip).toList();
        }, Set.of(80, 443));
    }

    @Test void aNormalPublicSiteIsAllowedAndTheVettedAddressIsReturned() {
        UrlSafetyGuard.Verdict v = guard(Map.of("example.org", List.of("93.184.216.34"))).check("https://example.org/page?x=1");
        assertThat(v.allowed()).isTrue();
        assertThat(v.address().getHostAddress()).isEqualTo("93.184.216.34");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ftp://example.org/", "file:///etc/passwd", "gopher://example.org/", "javascript:alert(1)", "data:text/html,hi", "jar:http://example.org/a.jar!/", "ws://example.org/"})
    void onlyHttpAndHttpsAreAllowed(String url) {
        assertThat(guard(Map.of("example.org", List.of("93.184.216.34"))).check(url).allowed()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://127.0.0.1/", "http://127.1/", "http://localhost/", "http://LOCALHOST/", "http://localhost./",
            "http://[::1]/", "http://[::]/", "http://0.0.0.0/", "http://10.0.0.5/", "http://172.16.0.1/", "http://172.31.255.255/",
            "http://192.168.1.1/", "http://169.254.169.254/latest/meta-data/", "http://[fd00::1]/", "http://[fe80::1]/",
            "http://100.64.0.1/", "http://224.0.0.1/", "http://255.255.255.255/", "http://[::ffff:127.0.0.1]/", "http://[::ffff:10.1.2.3]/",
            "http://2130706433/", "http://0x7f.0.0.1/", "http://017700000001/", "http://metadata.google.internal/", "http://service.internal/",
            "http://printer.local/", "http://db.corp/"})
    void internalAddressesAndNamesAreRefusedInEveryDisguise(String url) {
        // the real system resolver is used on purpose: literal forms (decimal, hex, octal, IPv6-mapped) must not slip through
        UrlSafetyGuard g = new UrlSafetyGuard(UrlSafetyGuard.SYSTEM, Set.of(80, 443));
        assertThat(g.check(url).allowed()).as(url).isFalse();
    }

    @Test void aHostWithOnePublicAndOnePrivateRecordIsRefused() {
        UrlSafetyGuard g = guard(Map.of("mixed.example", List.of("93.184.216.34", "10.0.0.9")));
        assertThat(g.check("http://mixed.example/").allowed()).isFalse();
        assertThat(g.check("http://mixed.example/").reason()).isEqualTo("INTERNAL_ADDRESS");
    }

    @Test void aNameThatResolvesToLoopbackIsRefused() {
        assertThat(guard(Map.of("evil.example", List.of("127.0.0.1"))).check("http://evil.example/").allowed()).isFalse();
    }

    @Test void dnsRebindingCannotChangeTheAddressWeConnectTo() {
        // The attacker's DNS answers public the first time and loopback the second. The guard hands the caller the
        // FIRST (vetted) address; the fetcher connects to it and never asks DNS again.
        AtomicInteger calls = new AtomicInteger();
        UrlSafetyGuard g = new UrlSafetyGuard(host -> List.of(ip(calls.getAndIncrement() == 0 ? "93.184.216.34" : "127.0.0.1")), Set.of(80, 443));
        UrlSafetyGuard.Verdict v = g.check("http://rebind.example/");
        assertThat(v.allowed()).isTrue();
        assertThat(v.address().getHostAddress()).isEqualTo("93.184.216.34");
        assertThat(calls.get()).isEqualTo(1);                       // resolved exactly once per check
        assertThat(g.check("http://rebind.example/").allowed()).isFalse();   // and every NEW check sees the second answer
    }

    @Test void userInfoPortsAndOddPortsAreRefused() {
        UrlSafetyGuard g = guard(Map.of("example.org", List.of("93.184.216.34")));
        assertThat(g.check("http://user:pass@example.org/").allowed()).isFalse();
        assertThat(g.check("http://good.com@example.org/").allowed()).isFalse();
        assertThat(g.check("http://example.org:22/").allowed()).isFalse();
        assertThat(g.check("http://example.org:6379/").allowed()).isFalse();
        assertThat(g.check("http://example.org:8080/").allowed()).isFalse();
        assertThat(g.check("https://example.org:443/").allowed()).isTrue();
    }

    @Test void garbageIsRefusedWithoutThrowing() {
        UrlSafetyGuard g = guard(Map.of());
        for (String s : new String[] {null, "", "   ", "http://", "http:///x", "not a url", "http://exa mple.org/", "http://example.org/\u0000", "http://" + "a".repeat(3000)}) {
            assertThat(g.check(s).allowed()).as(String.valueOf(s)).isFalse();
        }
        assertThat(g.check("http://unknown.example/").reason()).isEqualTo("UNRESOLVABLE");
    }

    @Test void classifiesTheSpecialRangesDirectly() {
        for (String s : new String[] {"127.0.0.1", "0.0.0.0", "10.1.1.1", "172.20.0.1", "192.168.0.1", "169.254.169.254", "100.100.100.100",
                "198.18.0.1", "224.0.0.5", "::1", "fc00::1", "fe80::1", "::ffff:192.168.0.1", "64:ff9b::7f00:1"}) {
            assertThat(UrlSafetyGuard.isInternal(ip(s))).as(s).isTrue();
        }
        for (String s : new String[] {"8.8.8.8", "93.184.216.34", "1.1.1.1", "2606:4700:4700::1111", "172.15.0.1", "172.32.0.1", "100.63.0.1", "100.128.0.1"}) {
            assertThat(UrlSafetyGuard.isInternal(ip(s))).as(s).isFalse();
        }
    }
}
