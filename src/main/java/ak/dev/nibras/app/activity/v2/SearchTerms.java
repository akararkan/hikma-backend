package ak.dev.nibras.app.activity.v2;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * "Same term" detection for search history (brief edge case 36). The key is only for comparing: the term the user typed
 * is always returned exactly as stored, zero-width non-joiner (U+200C) included.
 *
 * <p>Key = NFC, trimmed, runs of whitespace collapsed to one space, lower-cased (root locale), Arabic yeh (U+064A) as
 * Farsi/Kurdish yeh (U+06CC) and Arabic kaf (U+0643) as keheh (U+06A9). ZWNJ and ZWJ are not whitespace and are kept.</p>
 */
public final class SearchTerms {

    /** Whitespace incl. no-break and the typographic spaces; deliberately not U+200B..U+200D. */
    private static final Pattern SPACES = Pattern.compile("[\\s\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+");

    private SearchTerms() {}

    public static String key(String term) {
        if (term == null) return "";
        String s = Normalizer.normalize(term, Normalizer.Form.NFC);
        s = SPACES.matcher(s).replaceAll(" ").trim();
        s = s.toLowerCase(Locale.ROOT);
        s = s.replace('\u064A', '\u06CC').replace('\u0643', '\u06A9');
        return s;
    }

    public static boolean same(String a, String b) {
        return key(a).equals(key(b));
    }
}
