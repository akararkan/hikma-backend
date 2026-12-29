package ak.dev.nibras.app.chat.links;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * SSRF defence for link previews (spec §5): the SERVER fetches the page, so it must never be talked into reading
 * its own network. Every URL — and every redirect target, and the address a hostname resolves to RIGHT BEFORE the
 * connection — passes through here.
 *
 * <p>The guard resolves the host itself and judges EVERY address it returns (a host with one public and one
 * private record is refused). The caller must then connect to the vetted address, not re-resolve the name, which
 * is what defeats DNS-rebinding.</p>
 */
public final class UrlSafetyGuard {

    /** Seam so tests can play an attacker's DNS. */
    public interface Resolver { List<InetAddress> resolve(String host) throws UnknownHostException; }

    public static final Resolver SYSTEM = host -> List.of(InetAddress.getAllByName(host));

    public record Verdict(boolean allowed, String reason, InetAddress address, URI uri) {
        static Verdict ok(URI u, InetAddress a) { return new Verdict(true, null, a, u); }
        static Verdict no(String why) { return new Verdict(false, why, null, null); }
    }

    private static final Set<String> BLOCKED_HOSTS = Set.of("localhost", "localhost.localdomain", "ip6-localhost",
            "metadata.google.internal", "metadata", "instance-data", "kubernetes.default", "kubernetes.default.svc");
    private static final Set<String> BLOCKED_SUFFIXES = Set.of(".local", ".localhost", ".internal", ".intranet", ".lan",
            ".home", ".corp", ".private", ".svc", ".cluster.local");

    private final Resolver resolver;
    private final Set<Integer> allowedPorts;
    private final boolean allowInternal;

    public UrlSafetyGuard(Resolver resolver, Set<Integer> allowedPorts) {
        this(resolver, allowedPorts, false);
    }

    /** {@code allowInternal} exists ONLY so a test can point the fetcher at a loopback server; production never sets it. */
    UrlSafetyGuard(Resolver resolver, Set<Integer> allowedPorts, boolean allowInternal) {
        this.resolver = resolver;
        this.allowedPorts = allowedPorts;
        this.allowInternal = allowInternal;
    }

    public Verdict check(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 2048) return Verdict.no("BAD_URL");
        for (int i = 0; i < raw.length(); i++) if (raw.charAt(i) < 0x20 || raw.charAt(i) == 0x7f) return Verdict.no("BAD_URL");
        URI uri;
        try { uri = new URI(raw.trim()); } catch (Exception e) { return Verdict.no("BAD_URL"); }
        return check(uri);
    }

    public Verdict check(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return Verdict.no("SCHEME");
        if (uri.getRawUserInfo() != null) return Verdict.no("USERINFO");           // http://good.com@evil/ confusion
        String host = uri.getHost();
        if (host == null || host.isBlank()) return Verdict.no("NO_HOST");
        int port = uri.getPort() >= 0 ? uri.getPort() : (scheme.equals("https") ? 443 : 80);
        if (!allowedPorts.contains(port)) return Verdict.no("PORT");

        String h = host.toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (!allowInternal) {
            if (BLOCKED_HOSTS.contains(h)) return Verdict.no("INTERNAL_HOST");
            for (String s : BLOCKED_SUFFIXES) if (h.endsWith(s)) return Verdict.no("INTERNAL_HOST");
        }

        List<InetAddress> addrs;
        try { addrs = resolver.resolve(h.startsWith("[") ? h.substring(1, h.length() - 1) : h); }
        catch (UnknownHostException e) { return Verdict.no("UNRESOLVABLE"); }
        if (addrs == null || addrs.isEmpty()) return Verdict.no("UNRESOLVABLE");
        for (InetAddress a : addrs) {
            if (!allowInternal && isInternal(a)) return Verdict.no("INTERNAL_ADDRESS");
        }
        return Verdict.ok(uri, addrs.get(0));
    }

    /** Loopback, private, link-local (incl. the 169.254.169.254 metadata address), CGNAT, multicast, unspecified, ULA, mapped. */
    public static boolean isInternal(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress()) return true;
        byte[] b = a.getAddress();
        if (b.length == 4) return internalV4(b);
        // IPv6
        int b0 = b[0] & 0xFF, b1 = b[1] & 0xFF;
        if ((b0 & 0xFE) == 0xFC) return true;                                 // fc00::/7 unique local
        if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return true;                   // fe80::/10 link-local
        if (b0 == 0x20 && b1 == 0x01 && (b[2] & 0xFF) == 0x0D && (b[3] & 0xFF) == 0xB8) return true; // 2001:db8::/32 documentation
        boolean mapped = true;
        for (int i = 0; i < 10; i++) if (b[i] != 0) { mapped = false; break; }
        if (mapped && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {     // ::ffff:a.b.c.d — judge the embedded v4
            return internalV4(new byte[] {b[12], b[13], b[14], b[15]});
        }
        boolean allZeroPrefix = true;                                         // ::a.b.c.d (deprecated IPv4-compatible)
        for (int i = 0; i < 12; i++) if (b[i] != 0) { allZeroPrefix = false; break; }
        if (allZeroPrefix) return true;
        return b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B;   // 64:ff9b::/96 NAT64 can reach internal v4
    }

    private static boolean internalV4(byte[] b) {
        int a = b[0] & 0xFF, c = b[1] & 0xFF;
        if (a == 0 || a == 10 || a == 127) return true;
        if (a == 100 && c >= 64 && c <= 127) return true;                     // 100.64.0.0/10 CGNAT
        if (a == 169 && c == 254) return true;                                // link-local / cloud metadata
        if (a == 172 && c >= 16 && c <= 31) return true;
        if (a == 192 && c == 168) return true;
        if (a == 192 && c == 0 && (b[2] & 0xFF) == 0) return true;            // 192.0.0.0/24 IETF protocol
        if (a == 198 && (c == 18 || c == 19)) return true;                    // benchmarking
        if (a >= 224) return true;                                            // multicast + reserved + broadcast
        return false;
    }
}
