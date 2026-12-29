package ak.dev.nibras.app.feed.reels.viewer;

import java.text.BreakIterator;
import java.text.Normalizer;
import java.util.Locale;

/**
 * Display-name safety (Reels viewer spec §3.2), applied on save AND on render.
 *
 * <ul>
 *   <li>removes control characters and the hidden direction controls U+202A–U+202E, U+2066–U+2069, U+200E/U+200F,
 *       U+061C (they can flip how a name and the text after it are read);</li>
 *   <li>removes zero-width tricks (U+200B, U+200D, U+2060, U+FEFF, U+180E) but KEEPS the zero-width non-joiner U+200C,
 *       which Persian and Kurdish writing needs;</li>
 *   <li>collapses runs of white space; a name made only of invisible characters becomes empty;</li>
 *   <li>limits length in grapheme clusters (what a person sees as one character), never cutting a Kurdish letter
 *       with its marks or an emoji sequence in half;</li>
 *   <li>removes a trailing fake badge (check marks, a blue circle, a "verified" emoji) — the only badge is the
 *       server's {@code verified} flag.</li>
 * </ul>
 * Pure and thread-safe.
 */
public final class DisplayNames {

    private DisplayNames() { }

    /** Code points that look like a verification badge when they end a name. */
    private static final int[] BADGE_LIKE = {
            0x2713, 0x2714, 0x2611, 0x2705, 0x2611, 0x1F535, 0x1F7E6, 0x1F537, 0x1F539, 0x2B50, 0x1F31F, 0x2728,
            0x1F396, 0x1F3C5, 0x1F947, 0x1F4AF, 0x2122, 0x00AE, 0x24CB, 0x1F194, 0x267E, 0x1F530, 0x2611
    };

    /** The name as stored or shown; {@code null} when nothing visible is left. */
    public static String sanitize(String raw, int maxGraphemes, boolean stripFakeBadge) {
        if (raw == null) return null;
        String s = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder b = new StringBuilder(s.length());
        boolean lastSpace = false;
        int prevKept = -1;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200D) {
                // ZWJ joins emoji sequences (👨‍👩‍👧‍👦, 🏳️‍🌈): keep it between two pictographs, drop it anywhere else
                int next = i < s.length() ? s.codePointAt(i) : -1;
                if (prevKept >= 0 && next >= 0 && pictographic(prevKept) && pictographic(next)) {
                    b.appendCodePoint(cp);
                    lastSpace = false;
                }
                continue;
            }
            if (isDropped(cp)) continue;
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (!lastSpace && !b.isEmpty()) b.append(' ');
                lastSpace = true;
                continue;
            }
            b.appendCodePoint(cp);
            lastSpace = false;
            if (!(cp >= 0xFE00 && cp <= 0xFE0F) && !(cp >= 0x1F3FB && cp <= 0x1F3FF)) prevKept = cp;   // skip VS / skin tones
        }
        String out = b.toString().strip();
        if (stripFakeBadge) out = stripTrailingBadges(out);
        if (!hasVisible(out)) return null;
        return truncateGraphemes(out, maxGraphemes);
    }

    /** True when the raw name ended with something that looks like a badge (used to reject when policy says so). */
    public static boolean endsWithFakeBadge(String raw) {
        if (raw == null) return false;
        String s = sanitize(raw, Integer.MAX_VALUE, false);
        return s != null && !s.equals(stripTrailingBadges(s));
    }

    public static int graphemeCount(String s) {
        if (s == null || s.isEmpty()) return 0;
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(s);
        int n = 0;
        while (it.next() != BreakIterator.DONE) n++;
        return n;
    }

    public static String truncateGraphemes(String s, int max) {
        if (s == null || max <= 0 || max == Integer.MAX_VALUE) return s;
        BreakIterator it = BreakIterator.getCharacterInstance(Locale.ROOT);
        it.setText(s);
        int n = 0, end = 0;
        int next;
        while ((next = it.next()) != BreakIterator.DONE) {
            if (++n > max) break;
            end = next;
        }
        return n <= max ? s : s.substring(0, end).strip();
    }

    static boolean pictographic(int cp) {
        return Character.isExtendedPictographic(cp) || Character.isEmoji(cp);
    }

    static boolean isDropped(int cp) {
        if (cp == 0x200C) return false;                                   // ZWNJ: needed by Kurdish / Persian
        if (cp >= 0x202A && cp <= 0x202E) return true;                    // embeddings / overrides
        if (cp >= 0x2066 && cp <= 0x2069) return true;                    // isolates
        if (cp == 0x200E || cp == 0x200F || cp == 0x061C) return true;   // LRM / RLM / ALM
        if (cp == 0x200B || cp == 0x200D || cp == 0x2060 || cp == 0xFEFF || cp == 0x180E) return true;   // ZWJ: see sanitize()
        if (cp >= 0xFE00 && cp <= 0xFE0F) return false;                   // variation selectors belong to emoji
        if (cp >= 0xE0000 && cp <= 0xE007F) return cp != 0xE007F && (cp < 0xE0020 || cp > 0xE007E); // keep flag tags
        int t = Character.getType(cp);
        return t == Character.CONTROL || t == Character.UNASSIGNED || t == Character.PRIVATE_USE
                || t == Character.SURROGATE;
    }

    private static String stripTrailingBadges(String s) {
        String out = s;
        boolean changed = true;
        while (changed && !out.isEmpty()) {
            changed = false;
            int end = out.length();
            // skip trailing variation selectors / spaces
            int i = end;
            while (i > 0) {
                int cp = out.codePointBefore(i);
                if ((cp >= 0xFE00 && cp <= 0xFE0F) || cp == ' ' || cp == 0x20E3) { i -= Character.charCount(cp); continue; }
                break;
            }
            if (i == 0) break;
            int cp = out.codePointBefore(i);
            for (int badge : BADGE_LIKE) {
                if (cp == badge) {
                    out = out.substring(0, i - Character.charCount(cp)).strip();
                    changed = true;
                    break;
                }
            }
        }
        return out;
    }

    private static boolean hasVisible(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200C || (cp >= 0xFE00 && cp <= 0xFE0F)) continue;
            int t = Character.getType(cp);
            if (t == Character.FORMAT || t == Character.NON_SPACING_MARK || t == Character.ENCLOSING_MARK) continue;
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) continue;
            return true;
        }
        return false;
    }
}
