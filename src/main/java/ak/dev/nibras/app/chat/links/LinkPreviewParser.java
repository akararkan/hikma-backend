package ak.dev.nibras.app.chat.links;

import ak.dev.nibras.app.chat.location.TextHygiene;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts title / description / image from the first bytes of an HTML page. Regex over the head — no HTML engine
 * runs, no script executes (spec §5 "never run scripts"). Everything returned is plain text with hidden characters
 * removed and a length cap.
 */
public final class LinkPreviewParser {

    private LinkPreviewParser() {}

    private static final Pattern META = Pattern.compile("<meta\\s+((?:[^>\"']|\"[^\"]*\"|'[^']*')*?)/?>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile("([a-zA-Z:_-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')", Pattern.DOTALL);
    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public static LinkPreview parse(String html, URI base) {
        String head = html.length() > 262_144 ? html.substring(0, 262_144) : html;
        int bodyAt = indexOfIgnoreCase(head, "<body");
        if (bodyAt > 0) head = head.substring(0, bodyAt);

        String ogTitle = null, ogDesc = null, ogImage = null, ogSite = null, desc = null, twTitle = null, twImage = null;
        Matcher m = META.matcher(head);
        while (m.find()) {
            String key = null, content = null;
            Matcher a = ATTR.matcher(m.group(1));
            while (a.find()) {
                String name = a.group(1).toLowerCase(Locale.ROOT);
                String val = a.group(2) != null ? a.group(2) : a.group(3);
                if (name.equals("property") || name.equals("name")) key = val.toLowerCase(Locale.ROOT);
                else if (name.equals("content")) content = val;
            }
            if (key == null || content == null) continue;
            switch (key) {
                case "og:title" -> ogTitle = content;
                case "og:description" -> ogDesc = content;
                case "og:image", "og:image:url", "og:image:secure_url" -> { if (ogImage == null) ogImage = content; }
                case "og:site_name" -> ogSite = content;
                case "description" -> desc = content;
                case "twitter:title" -> twTitle = content;
                case "twitter:image" -> twImage = content;
                default -> { }
            }
        }
        String title = first(ogTitle, twTitle);
        if (title == null) {
            Matcher t = TITLE.matcher(head);
            if (t.find()) title = t.group(1);
        }
        String image = absoluteHttp(first(ogImage, twImage), base);
        return new LinkPreview(base.toString(), text(title, 200), text(first(ogDesc, desc), 300), image, text(ogSite, 80));
    }

    private static String first(String a, String b) { return a != null && !a.isBlank() ? a : (b != null && !b.isBlank() ? b : null); }

    /** Decode the few entities that matter, drop tags and hidden characters, collapse space, cap length. */
    static String text(String raw, int max) {
        if (raw == null) return null;
        String s = raw.replaceAll("<[^>]*>", " ")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ");
        String cleaned = TextHygiene.clean(decodeNumeric(s), Integer.MAX_VALUE);     // hidden characters first …
        if (cleaned == null) return null;
        return TextHygiene.clean(cleaned.replaceAll("\\s+", " "), max);               // … then tidy the spaces and cap
    }

    private static String decodeNumeric(String s) {
        Matcher m = Pattern.compile("&#(x?)([0-9a-fA-F]{1,6});").matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String rep = "";
            try {
                int cp = Integer.parseInt(m.group(2), m.group(1).isEmpty() ? 10 : 16);
                if (Character.isValidCodePoint(cp)) rep = new String(Character.toChars(cp));
            } catch (NumberFormatException ignored) { /* leave empty */ }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** Resolves a possibly relative image URL against the page; only http(s) is kept. The image is NOT fetched here. */
    static String absoluteHttp(String raw, URI base) {
        if (raw == null || raw.isBlank() || raw.length() > 2048) return null;
        try {
            URI u = base.resolve(raw.trim());
            String sch = u.getScheme();
            return sch != null && (sch.equalsIgnoreCase("http") || sch.equalsIgnoreCase("https")) && u.getHost() != null ? u.toString() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int indexOfIgnoreCase(String s, String needle) {
        return s.toLowerCase(Locale.ROOT).indexOf(needle);
    }
}
