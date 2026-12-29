package ak.dev.nibras.app.feed.core;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * Opaque, stable cursors (§24: cursor-based pagination, never offsets). A cursor is the
 * microsecond epoch of the oldest raw row of the previous window plus a prefix that says
 * what it is — clients treat it as a black box, servers can change the encoding behind
 * the version byte.
 */
public final class Cursors {

    private Cursors() { }

    public static String encode(String prefix, Instant at) {
        if (at == null) return null;
        long micros = at.getEpochSecond() * 1_000_000L + at.getNano() / 1_000L;
        String raw = "v1:" + micros;
        return prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** @return the instant, or {@code null} for a missing / malformed cursor (= first page). */
    public static Instant decode(String prefix, String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String p = prefix + "_";
            String body = cursor.startsWith(p) ? cursor.substring(p.length()) : cursor;
            String raw = new String(Base64.getUrlDecoder().decode(body), StandardCharsets.UTF_8);
            if (!raw.startsWith("v1:")) return Instant.parse(cursor);   // tolerate plain ISO instants
            long micros = Long.parseLong(raw.substring(3));
            return Instant.ofEpochSecond(micros / 1_000_000L, (micros % 1_000_000L) * 1_000L);
        } catch (Exception e) {
            try { return Instant.parse(cursor); } catch (Exception ignored) { return null; }
        }
    }
}
