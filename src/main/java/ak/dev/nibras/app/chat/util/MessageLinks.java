package ak.dev.nibras.app.chat.util;

import java.util.regex.Pattern;

/** Detects links in message bodies/captions (drives the LINK gallery rows). */
public final class MessageLinks {

    private static final Pattern LINK = Pattern.compile("(?i)\\bhttps?://\\S+|\\bt\\.me/\\S+");

    private MessageLinks() {}

    /** True when the body contains an http(s) or t.me link (the LINK gallery). */
    public static boolean hasLink(String body) {
        return body != null && LINK.matcher(body).find();
    }
}
