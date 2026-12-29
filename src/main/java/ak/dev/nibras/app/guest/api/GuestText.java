package ak.dev.nibras.app.guest.api;

import java.text.Normalizer;
import java.util.regex.Pattern;

/** Text clean-up for guest answers (control, line/paragraph separators and bidi override characters become spaces; length caps by code point). */
public final class GuestText {

    private GuestText() { }

    private static final Pattern BAD = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]");
    private static final Pattern BAD_KEEP_NEWLINE = Pattern.compile("(?!\\n)[\\p{Cc}\\p{Zl}\\p{Zp}\\u200B\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]");
    private static final Pattern RUN = Pattern.compile("[ \\t\\u00A0]+");

    /** A single-line name. */
    public static String line(String s, int maxCodePoints) {
        if (s == null) return null;
        String t = BAD.matcher(Normalizer.normalize(s, Normalizer.Form.NFC)).replaceAll(" ");
        return cut(RUN.matcher(t).replaceAll(" ").strip(), maxCodePoints);
    }

    /** Free text (caption, comment): line breaks kept, other control characters removed. */
    public static String body(String s, int maxCodePoints) {
        if (s == null) return null;
        String t = Normalizer.normalize(s, Normalizer.Form.NFC).replace("\r\n", "\n").replace('\r', '\n');
        t = BAD_KEEP_NEWLINE.matcher(t).replaceAll(" ");
        return cut(t.strip(), maxCodePoints);
    }

    private static String cut(String s, int n) {
        int len = s.codePointCount(0, s.length());
        return len <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
    }
}
