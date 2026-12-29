package ak.dev.nibras.app.activity.v2;

import jakarta.servlet.http.HttpServletResponse;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/** Response headers and time format shared by every Your Activity v2 endpoint (privacy rule 3). */
public final class ActivityHttp {

    public static final String CACHE_CONTROL = "private, no-store";
    public static final String VARY = "Authorization";

    /** Millisecond ISO-8601 in UTC, always three fraction digits: {@code 2026-12-26T09:00:00.000Z}. */
    private static final DateTimeFormatter ISO_MS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private ActivityHttp() {}

    /** Neither a CDN nor a shared proxy may keep a copy, and a cache must key on the caller. */
    public static void applyNoStore(HttpServletResponse res) {
        res.setHeader("Cache-Control", CACHE_CONTROL);
        res.setHeader("Pragma", "no-cache");
        res.addHeader("Vary", VARY);
    }

    public static String iso(Instant t) {
        return t == null ? null : ISO_MS.format(t.truncatedTo(ChronoUnit.MILLIS));
    }
}
