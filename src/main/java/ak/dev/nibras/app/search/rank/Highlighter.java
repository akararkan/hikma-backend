package ak.dev.nibras.app.search.rank;

import ak.dev.nibras.app.search.text.TextNormalizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Highlight ranges for the client (spec §9). A "word" is a run of letters / marks / digits in the ORIGINAL text; it is
 * normalized with the same normalizer as the index and compared with the query's strict tokens (full weight) or loose
 * tokens (so a Latin-keyboard Kurdish query still marks the Arabic-script word). Ranges are
 * {@code [start, end)} in UTF-16 code units — the unit a JavaScript string index uses — so RTL text, mixed scripts and
 * combining marks need no client-side conversion. Direction is decided by the client per text block.
 */
public final class Highlighter {

    private Highlighter() { }

    public record Range(int start, int end, boolean loose) { }

    public static List<Range> ranges(String text, Set<String> strictTokens, Set<String> looseTokens) { return ranges(text, strictTokens, looseTokens, null); }

    /** @param lang when given, loose comparison uses the same light stem as the index (so "goals" marks "goal"). */
    public static List<Range> ranges(String text, Set<String> strictTokens, Set<String> looseTokens, String lang) {
        if (text == null || text.isEmpty()) return List.of();
        List<Range> out = new ArrayList<>();
        int i = 0, n = text.length();
        while (i < n) {
            int cp = text.codePointAt(i);
            if (isWordPart(cp)) {
                int start = i;
                while (i < n) {
                    int c = text.codePointAt(i);
                    if (!isWordPart(c)) break;
                    i += Character.charCount(c);
                }
                String word = text.substring(start, i);
                String strict = TextNormalizer.strict(word);
                if (!strict.isEmpty()) {
                    if (strictTokens.contains(strict)) out.add(new Range(start, i, false));
                    else if (looseTokens.contains(TextNormalizer.looseOfStrict(strict)) || (lang != null && looseTokens.contains(TextNormalizer.looseStemOfStrict(strict, lang)))) out.add(new Range(start, i, true));
                }
            } else {
                i += Character.charCount(cp);
            }
        }
        return out;
    }

    private static boolean isWordPart(int cp) {
        if (Character.isLetterOrDigit(cp)) return true;
        int t = Character.getType(cp);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK || cp == 0x200C || cp == 0x0640;
    }
}
