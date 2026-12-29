package ak.dev.nibras.app.guest.api;

import java.util.regex.Pattern;

/** URL clean-up for guest answers: media paths are the app's own proxy paths or https URLs; anything else is dropped. */
public final class GuestUrls {

    private GuestUrls() { }

    private static final Pattern PROXY_PATH = Pattern.compile("^/api/v1/media/[A-Za-z0-9/_.~%-]{1,400}$");
    private static final Pattern HTTPS = Pattern.compile("^https://[^\\s\\u0000-\\u001f\\u007f]{1,600}$");

    /** The URL to show, or null. A proxy-relative path gets {@code mediaBase} in front when one is configured. */
    public static String publicUrl(String stored, String mediaBase) {
        if (stored == null) return null;
        String s = stored.trim();
        if (PROXY_PATH.matcher(s).matches()) {
            return mediaBase == null || mediaBase.isBlank() ? s : stripSlash(mediaBase) + s;
        }
        return HTTPS.matcher(s).matches() ? s : null;
    }

    public static boolean isProxyPath(String s) { return s != null && PROXY_PATH.matcher(s).matches(); }

    private static String stripSlash(String s) { return s.endsWith("/") ? s.substring(0, s.length() - 1) : s; }
}
