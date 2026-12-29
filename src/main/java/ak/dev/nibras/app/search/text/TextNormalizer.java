package ak.dev.nibras.app.search.text;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * THE shared normalizer for tags, queries and indexed text (Tag &amp; Search spec §4.2). Every tag, every query and every
 * indexed field goes through this one class so behaviour is identical on both sides of the index.
 *
 * <p>Two keys per string:</p>
 * <ul>
 *   <li><b>strict</b> — identity and exact match. Unicode NFKC, root-locale lowercase (never the system / Turkish locale),
 *       digits to ASCII, Arabic diacritics / tatweel / Quranic marks removed, alef variants unified, Arabic kaf/yeh
 *       unified to the Persian-Kurdish forms. Sorani letters (ڕ ڵ ێ ۆ ە ڤ) and Kurmanji Hawar letters (ç ş ê î û)
 *       stay distinct. ZWNJ is removed (it is kept only in display forms).</li>
 *   <li><b>loose</b> — tolerance for keyboard variants. Everything strict does, plus Sorani letters folded to their
 *       Arabic-keyboard equivalents (ڕ→ر ڵ→ل ێ→ی ۆ→و ە→ه, and also ڤ→ف ھ→ه ة→ه), and Latin diacritics stripped
 *       (ç→c ş→s ê→e î→i û→u, dotless ı→i). A loose match scores below a strict match.</li>
 * </ul>
 */
public final class TextNormalizer {

    private TextNormalizer() { }

    public static final int MIN_TAG_LENGTH = 2;
    public static final int MAX_TAG_LENGTH = 64;

    /** A tag's three forms. {@code display} keeps ZWNJ (Persian / Kurdish writing needs it) but no bidi controls. */
    public record TagKeys(String canonical, String loose, String display) { }

    // ── public API ──────────────────────────────────────────────────────────────

    /** Strict normalization of free text: tokens separated by single spaces. */
    public static String strict(String text) {
        return squash(basic(text, false));
    }

    /** Loose normalization of free text. */
    public static String loose(String text) {
        return squash(foldLoose(basic(text, false)));
    }

    public static List<String> strictTokens(String text) { return split(strict(text)); }

    public static List<String> looseTokens(String text) { return split(loose(text)); }

    /**
     * Loose form WITH light stemming, for document text and query words only (never for tags, handles or names). {@code lang} is the
     * detected language of the text ({@code ar | ckb | kmr | en | und}).
     */
    public static String looseStem(String text, String lang) {
        StringBuilder sb = new StringBuilder();
        for (String t : strictTokens(text)) { if (sb.length() > 0) sb.append(' '); sb.append(LightStemmer.stem(foldLoose(t), lang)); }
        return sb.toString();
    }

    public static String looseStemOfStrict(String strictToken, String lang) { return LightStemmer.stem(foldLoose(strictToken), lang); }

    /** Loose fold of an already strict-normalized token. */
    public static String looseOfStrict(String strictToken) { return foldLoose(strictToken); }

    /**
     * Keys for one tag (with or without a leading hash). {@code null} when the text is not a valid tag: empty, shorter
     * than {@value #MIN_TAG_LENGTH} or longer than {@value #MAX_TAG_LENGTH} characters after normalization,
     * digits-only, or without a single letter.
     */
    public static TagKeys tagKeys(String raw) {
        if (raw == null) return null;
        String s = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip();
        while (!s.isEmpty() && s.charAt(0) == '#') s = s.substring(1);
        String display = displayForm(s);
        if (display.isEmpty()) return null;
        // words inside a tag are separated by '_' (hyphen and dot are treated like it); the joined form is the loose key
        String canonical = basic(s, true).replace(' ', '_');
        canonical = collapseUnderscores(canonical);
        int len = canonical.codePointCount(0, canonical.length());
        if (len < MIN_TAG_LENGTH || len > MAX_TAG_LENGTH) return null;
        if (!hasLetter(canonical)) return null;
        String loose = foldLoose(canonical).replace("_", "");
        return new TagKeys(canonical, loose, display);
    }

    /** True when the text has at least one Unicode letter. */
    public static boolean hasLetter(String s) {
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            if (Character.isLetter(cp)) return true;
            i += Character.charCount(cp);
        }
        return false;
    }

    /** The joined (no separator) form of a canonical tag key — the alias candidate for {@code my_tag} vs {@code mytag}. */
    public static String joined(String canonicalKey) { return canonicalKey.replace("_", ""); }

    // ── pipeline ────────────────────────────────────────────────────────────────

    /**
     * @param tagMode when true, punctuation inside the word is dropped / hyphens and dots become word separators that
     *                survive as {@code ' '} (the caller turns them into '_').
     */
    private static String basic(String text, boolean tagMode) {
        if (text == null || text.isEmpty()) return "";
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);

            if (type == Character.FORMAT) continue;                 // ZWNJ, ZWJ, bidi marks / isolates, BOM, soft hyphen …
            if (isArabicStrip(cp)) continue;                        // tatweel, harakat, Quranic marks
            cp = Character.toLowerCase(cp);                         // root-locale (Character.* is locale independent)
            if (type == Character.DECIMAL_DIGIT_NUMBER) {           // Arabic-Indic, Persian and every other script's digits
                out.append((char) ('0' + Character.digit(cp, 10)));
                continue;
            }
            cp = foldArabicLetter(cp);
            if (cp == '\'' || cp == '’' || cp == 'ʼ' || cp == 'ʻ') continue;   // don't → dont
            if (Character.isLetter(cp) || Character.isDigit(cp) || isMark(cp)) {
                out.appendCodePoint(cp);
            } else if (cp == '_' || cp == '-' || cp == '.' || cp == '·' || Character.isWhitespace(cp) || Character.isISOControl(cp)) {
                out.append(' ');
            } else if (tagMode) {
                // punctuation / symbols / emoji inside a tag are dropped without splitting it
            } else {
                out.append(' ');
            }
        }
        // Java's toLowerCase on code points never uses the default locale, but combining sequences from a leading
        // dotted capital I (İ → i + U+0307) must not survive in strict keys of Turkish text typed in Latin
        return Normalizer.normalize(out.toString(), Normalizer.Form.NFKC);
    }

    private static String foldLoose(String s) {
        if (s.isEmpty()) return s;
        // 1) Latin diacritics: decompose and drop every combining mark (ç ş ê î û → c s e i u; İ → i)
        String d = Normalizer.normalize(s, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(d.length());
        for (int i = 0; i < d.length(); ) {
            int cp = d.codePointAt(i);
            i += Character.charCount(cp);
            if (isMark(cp)) continue;
            switch (cp) {
                case 'ı' -> out.append('i');            // dotless i
                case 'ڕ' -> out.append('ر');
                case 'ڵ' -> out.append('ل');
                case 'ێ' -> out.append('ی');
                case 'ۆ' -> out.append('و');
                case 'ە' -> out.append('ه');
                case 'ھ' -> out.append('ه');
                case 'ة' -> out.append('ه');
                case 'ڤ' -> out.append('ف');
                case 'ي', 'ى' -> out.append('ی');       // arrives from NFD of ئ / ؤ composed forms
                case 'ك' -> out.append('ک');
                default -> out.appendCodePoint(cp);
            }
        }
        return Normalizer.normalize(out.toString(), Normalizer.Form.NFC);
    }

    private static int foldArabicLetter(int cp) {
        return switch (cp) {
            case 'أ', 'إ', 'آ', 'ٱ' -> 'ا';
            case 'ك' -> 'ک';
            case 'ي', 'ى' -> 'ی';
            default -> cp;
        };
    }

    private static boolean isArabicStrip(int cp) {
        return cp == 0x0640                                  // tatweel
                || (cp >= 0x064B && cp <= 0x065F)            // harakat, hamza marks
                || cp == 0x0670                              // superscript alef
                || (cp >= 0x06D6 && cp <= 0x06DC)            // Quranic annotation signs
                || (cp >= 0x06DF && cp <= 0x06E4)
                || cp == 0x06E7 || cp == 0x06E8
                || (cp >= 0x06EA && cp <= 0x06ED);
    }

    private static boolean isMark(int cp) {
        int t = Character.getType(cp);
        return t == Character.NON_SPACING_MARK || t == Character.COMBINING_SPACING_MARK || t == Character.ENCLOSING_MARK;
    }

    /** NFKC with bidi / format controls removed — ZWNJ is kept. */
    private static String displayForm(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200C) { out.appendCodePoint(cp); continue; }
            if (Character.getType(cp) == Character.FORMAT) continue;
            if (Character.isISOControl(cp)) continue;
            if (Character.isLetter(cp) || Character.isDigit(cp) || isMark(cp) || cp == '_') out.appendCodePoint(cp);
            else if (cp == '-' || cp == '.') out.append('_');
        }
        return out.toString();
    }

    private static String collapseUnderscores(String s) {
        String r = s.replaceAll("_+", "_");
        if (r.startsWith("_")) r = r.substring(1);
        if (r.endsWith("_")) r = r.substring(0, r.length() - 1);
        return r;
    }

    private static String squash(String s) {
        return s.isEmpty() ? s : s.trim().replaceAll(" {2,}", " ");
    }

    private static List<String> split(String normalized) {
        if (normalized.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : normalized.split(" ")) if (!t.isEmpty()) out.add(t);
        return out;
    }

    /** Test helper: proves nothing here depends on the JVM default locale. */
    static String lowerRoot(String s) { return s.toLowerCase(Locale.ROOT); }
}
