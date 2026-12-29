package ak.dev.nibras.app.moderation.text.rules;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Text moderation rules: what to do with a piece of user text.
 *
 * <p>Exact port of {@code docs/moderation/code/textmod.ts} (BRIEF Appendix A). Pure functions: no network, no storage, no model, no
 * clock, no logging (a text, a score or a word-list entry must never reach a log). The contract with the TypeScript original is
 * {@code src/test/resources/moderation/text/golden.json}: every record of it must come out the same here.
 *
 * <p>JavaScript details that matter and how they are matched (BRIEF 7.4):
 * <ul>
 *   <li>{@code Array.from(s).length} and {@code for (const ch of s)} work on code points: {@code codePointCount} / {@code codePoints()}.</li>
 *   <li>{@code \p{L}} and {@code \p{N}} are Java {@code \p{L}} / {@code \p{N}}; never {@code \w} or {@code \s} (JavaScript {@code trim()} and
 *       {@code \s} use a wider set than Java's {@code String.trim()}: see {@link #jsTrim}).</li>
 *   <li>Lower case is {@code toLowerCase(Locale.ROOT)}; NFC for {@link #prepareText}, NFKD for {@link #normalizeForMatch}.</li>
 *   <li>String {@code <} / {@code >} in JavaScript compares UTF-16 units, exactly like {@link String#compareTo}.</li>
 *   <li>Scores are doubles and are compared with {@code >=} exactly like the original.</li>
 * </ul>
 *
 * <p>Typed values are plain strings (surface, language, action, category, reason) so that a wrong value from outside (a client, a database
 * row, a configuration file) is handled by the same fail-open rule as in the original instead of by an enum conversion error.
 */
public final class TextMod {

    private TextMod() {
    }

    // ───────────────────────── result type ─────────────────────────

    /** Either a value or a refusal {@code code}. */
    public sealed interface Result<T> permits Ok, Fail {
        boolean ok();

        /** The value; only valid when {@link #ok()}. */
        T value();

        /** The refusal code; only valid when not {@link #ok()}. */
        String code();
    }

    public record Ok<T>(T value) implements Result<T> {
        @Override
        public boolean ok() {
            return true;
        }

        @Override
        public String code() {
            throw new IllegalStateException("ok result has no code");
        }
    }

    public record Fail<T>(String code) implements Result<T> {
        @Override
        public boolean ok() {
            return false;
        }

        @Override
        public T value() {
            throw new IllegalStateException("failed result has no value: " + code);
        }
    }

    static <T> Result<T> ok(T value) {
        return new Ok<>(value);
    }

    static <T> Result<T> fail(String code) {
        return new Fail<>(code);
    }

    // ───────────────────────── vocabulary ─────────────────────────

    public static final List<String> SURFACES = List.of("username", "display_name", "tag", "bio", "caption", "comment", "reply", "chat", "search");
    public static final List<String> LANGS = List.of("ckb", "kmr", "ar", "en", "other", "unknown");
    public static final List<String> PROFILES = List.of("identity", "public", "private", "search");
    public static final Map<String, String> PROFILE_OF = Map.of(
            "username", "identity", "display_name", "identity", "tag", "identity",
            "bio", "public", "caption", "public", "comment", "public", "reply", "public",
            "chat", "private", "search", "search");
    public static final List<String> ACTIONS = List.of("allow", "nudge", "limit", "hold", "block", "escalate");
    public static final List<String> COVERAGES = List.of("strong", "medium", "none");
    /** How well the classifier knows each language, from its model card: English strong, Arabic medium, Kurdish not listed at all. */
    public static final Map<String, String> COVERAGE = Map.of("en", "strong", "ar", "medium", "ckb", "none", "kmr", "none", "other", "none", "unknown", "none");
    public static final List<String> LEX_CATEGORIES = List.of("threat", "hate", "harassment", "sexual", "profanity", "self_harm", "minor_sexual");
    public static final List<String> LEX_MATCHES = List.of("word", "prefix", "phrase");

    // ───────────────────────── JavaScript helpers ─────────────────────────

    private static boolean isJsSpace(int c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0xA0 || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000 || c == 0xFEFF;
    }

    /** {@code String.prototype.trim()} of JavaScript (not Java's, which only strips characters up to U+0020). */
    static String jsTrim(String s) {
        int a = 0, b = s.length();
        while (a < b && isJsSpace(s.charAt(a))) a++;
        while (b > a && isJsSpace(s.charAt(b - 1))) b--;
        return s.substring(a, b);
    }

    private static int cpCount(String s) {
        return s.codePointCount(0, s.length());
    }

    private static String cpString(int cp) {
        return new String(Character.toChars(cp));
    }

    private static boolean isLetter(int cp) {
        return Character.isLetter(cp);   // \p{L}: Lu Ll Lt Lm Lo
    }

    private static boolean isNumber(int cp) {
        int t = Character.getType(cp);   // \p{N}: Nd Nl No
        return t == Character.DECIMAL_DIGIT_NUMBER || t == Character.LETTER_NUMBER || t == Character.OTHER_NUMBER;
    }

    private static String nfc(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    private static String nfkd(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKD);
    }

    // ───────────────────────── 1. prepare the text ─────────────────────────

    public static final int MAX_TEXT_CHARS = 6000;
    private static final Pattern LINE_BREAKS = Pattern.compile("\\r\\n?|\\u2028|\\u2029|\\u0085");
    private static final Pattern INVISIBLE_RE = Pattern.compile("[\\u00AD\\u200B-\\u200F\\u2060\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]");
    private static final Pattern CTRL_RE = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F-\\u009F]");
    private static final Pattern SPACE_RE = Pattern.compile("[ \\t\\u00A0\\u1680\\u2002-\\u200A\\u202F\\u205F\\u3000]+");
    private static final Pattern SPACE_AROUND_NL = Pattern.compile(" ?\\n ?");
    private static final Pattern MANY_NL = Pattern.compile("\\n{3,}");

    /**
     * Clean what the model sees: one Unicode form, no hidden characters (they split words and dodge filters), tidy spaces.
     * Counts code points, not UTF-16 units. Anything that is not a {@link String} is {@code not_text}.
     */
    public static Result<String> prepareText(Object raw) {
        if (!(raw instanceof String str)) return fail("not_text");
        String s = nfc(str);
        s = LINE_BREAKS.matcher(s).replaceAll("\n");
        s = INVISIBLE_RE.matcher(s).replaceAll("");
        s = CTRL_RE.matcher(s).replaceAll(" ");
        s = SPACE_RE.matcher(s).replaceAll(" ");
        s = SPACE_AROUND_NL.matcher(s).replaceAll("\n");
        s = MANY_NL.matcher(s).replaceAll("\n\n");
        s = jsTrim(s);
        if (s.isEmpty()) return fail("empty");
        if (cpCount(s) > MAX_TEXT_CHARS) return fail("too_long");
        return ok(s);
    }

    public static final int CHUNK_CHARS = 1000, CHUNK_MIN = 600, MAX_CHUNKS = 10;
    private static final Set<Integer> BREAKS = Set.of((int) '\n', (int) ' ', 0x060C, 0x061B, 0x061F, (int) '.', (int) '!', (int) '?', (int) ':', (int) ';', (int) ',', 0x06D4);

    /** Pieces of at most 1000 code points, cut after a space or sentence mark when there is one. Up to 6000 code points are always covered. */
    public static List<String> chunkText(String text) {
        int[] cp = text.codePoints().toArray();
        List<String> out = new ArrayList<>();
        int i = 0;
        while (i < cp.length && out.size() < MAX_CHUNKS) {
            int end = Math.min(i + CHUNK_CHARS, cp.length);
            if (end < cp.length) {
                int j = end;
                while (j > i + CHUNK_MIN && !BREAKS.contains(cp[j - 1])) j--;
                if (j > i + CHUNK_MIN) end = j;
            }
            String piece = jsTrim(new String(cp, i, end - i));
            if (!piece.isEmpty()) out.add(piece);
            i = end;
        }
        return out;
    }

    /** The score of the whole text and whether every piece was scored. */
    public record Combined(Double score, boolean complete) {
    }

    /**
     * One score for the whole text: the highest piece. If a piece failed ({@code null}, NaN, infinite or not from 0 to 1) the score is
     * from the others and {@code complete} is false.
     */
    public static Combined combineChunks(List<Double> scores) {
        Double best = null;
        boolean complete = !scores.isEmpty();
        for (Double s : scores) {
            if (s == null || !Double.isFinite(s) || s < 0 || s > 1) {
                complete = false;
                continue;
            }
            if (best == null || s > best) best = s;
        }
        return new Combined(best, complete);
    }

    // ───────────────────────── 2. language (a cheap rule-based guess) ─────────────────────────

    public record Detected(String lang, List<String> langs, double confidence) {
    }

    private static final Set<Integer> KURDISH_ONLY = Set.of(0x0695, 0x06B5, 0x06C6, 0x06CE, 0x06D5, 0x06A4);   // ڕ ڵ ۆ ێ ە ڤ
    private static final Set<Integer> PERSIAN_LIKE = Set.of(0x067E, 0x0686, 0x0698, 0x06AF, 0x06A9, 0x06CC);   // پ چ ژ گ ک ی
    private static final Set<Integer> ARABIC_ONLY = Set.of(0x064A, 0x0643, 0x0629, 0x0649);                     // ي ك ة ى
    private static final Set<String> KMR_WORDS = Set.of("\u00FB", "ez", "tu", "ew", "em", "h\u00FBn", "ji", "di", "bi", "li", "ne", "ku", "ev", "na", "er\u00EA", "b\u00EA", "j\u00EE", "\u00E7i", "k\u00EE", "\u00E7awa", "ba\u015F", "spas");
    private static final Set<String> EN_WORDS = Set.of("the", "and", "is", "you", "are", "to", "of", "a", "in", "that", "it", "for", "i", "not", "with", "this", "be", "on", "my", "me", "your", "what", "do", "have");
    private static final Pattern NOT_LETTERS = Pattern.compile("[^\\p{L}]+");

    private static boolean isArabicScript(int c) {
        return (c >= 0x0600 && c <= 0x06FF) || (c >= 0x0750 && c <= 0x077F) || (c >= 0xFB50 && c <= 0xFDFF) || (c >= 0xFE70 && c <= 0xFEFF);
    }

    private static boolean isLatinLetter(int c) {
        return (c >= 0x41 && c <= 0x5A) || (c >= 0x61 && c <= 0x7A) || (c >= 0xC0 && c <= 0x24F && c != 0xD7 && c != 0xF7);
    }

    private record Part(String lang, int n, double conf) {
    }

    /** Which language is this? Only for choosing word lists and thresholds. */
    public static Detected detectLanguage(String text) {
        int arabic = 0, latin = 0, other = 0, kurdish = 0, persian = 0, arabicOnly = 0, turkish = 0, kmrLetters = 0;
        int[] cps = text.codePoints().toArray();
        for (int c : cps) {
            if (isArabicScript(c)) {
                if (!isLetter(c)) continue;
                arabic++;
                if (KURDISH_ONLY.contains(c)) kurdish++;
                else if (PERSIAN_LIKE.contains(c)) persian++;
                else if (ARABIC_ONLY.contains(c)) arabicOnly++;
            } else if (isLatinLetter(c)) {
                latin++;
                if (c == 0x11F || c == 0x131 || c == 0xF6 || c == 0xFC || c == 0x130 || c == 0xD6 || c == 0xDC || c == 0x11E) turkish++;
                if (c == 0xEA || c == 0xEE || c == 0xFB || c == 0xCA || c == 0xCE || c == 0xDB) kmrLetters++;
            } else if (isLetter(c)) {
                other++;
            }
        }
        int total = arabic + latin + other;
        if (total < 3) return new Detected("unknown", List.of("unknown"), 0);
        List<Part> parts = new ArrayList<>();
        if (arabic > 0) {
            if (kurdish >= 1) parts.add(new Part("ckb", arabic, kurdish >= 3 ? 0.95 : 0.8));
            else if (arabicOnly >= 1 && persian == 0) parts.add(new Part("ar", arabic, 0.85));
            else if (persian >= 1) parts.add(new Part("other", arabic, 0.5));
            else parts.add(new Part("ar", arabic, 0.6));
        }
        if (latin > 0) {
            int kmr = 0, en = 0;
            for (String w : NOT_LETTERS.split(text.toLowerCase(Locale.ROOT))) {
                if (w.isEmpty()) continue;
                if (KMR_WORDS.contains(w)) kmr++;
                if (EN_WORDS.contains(w)) en++;
            }
            if (turkish >= 1 && kmrLetters == 0) parts.add(new Part("other", latin, 0.6));
            else if (kmr > en || (kmrLetters >= 1 && en == 0)) parts.add(new Part("kmr", latin, kmr >= 2 ? 0.85 : 0.65));
            else parts.add(new Part("en", latin, en >= 2 ? 0.9 : 0.6));
        }
        if (other > 0) parts.add(new Part("other", other, 0.8));
        parts.sort((a, b) -> Integer.compare(b.n(), a.n()));   // stable, like JavaScript's sort
        Part main = parts.get(0);
        List<String> langs = new ArrayList<>();
        for (Part p : parts) if ((double) p.n() / total >= 0.25 && !langs.contains(p.lang())) langs.add(p.lang());
        if (!langs.contains(main.lang())) langs.add(0, main.lang());
        return new Detected(main.lang(), List.copyOf(langs), main.conf());
    }

    // ───────────────────────── 3. word list ─────────────────────────

    private static final Pattern MARKS_RE = Pattern.compile("[\\u0300-\\u036F\\u0640\\u064B-\\u065F\\u0670\\u06D6-\\u06ED]");
    private static final Map<Integer, String> FOLD = Map.ofEntries(
            Map.entry(0x064A, "\u06CC"), Map.entry(0x0649, "\u06CC"), Map.entry(0x06D0, "\u06CC"), Map.entry(0x06CE, "\u06CC"),   // ي ى ې ێ -> ی
            Map.entry(0x0643, "\u06A9"),                                                                                         // ك -> ک
            Map.entry(0x0629, "\u0647"), Map.entry(0x06D5, "\u0647"), Map.entry(0x06BE, "\u0647"),                               // ة ە ھ -> ه
            Map.entry(0x06C6, "\u0648"), Map.entry(0x06C7, "\u0648"),                                                            // ۆ ۇ -> و
            Map.entry(0x0695, "\u0631"), Map.entry(0x06B5, "\u0644"), Map.entry(0x0671, "\u0627"));                              // ڕ -> ر, ڵ -> ل, ٱ -> ا
    private static final Map<Integer, Integer> LEET = Map.of((int) '0', (int) 'o', (int) '1', (int) 'i', (int) '3', (int) 'e', (int) '4', (int) 'a', (int) '5', (int) 's', (int) '7', (int) 't');
    private static final Pattern AT_IN_WORD = Pattern.compile("([a-z0-9])@(?=[a-z0-9])");
    private static final Pattern DOLLAR_IN_WORD = Pattern.compile("([a-z0-9])\\$(?=[a-z0-9])");
    private static final Pattern NOT_LETTER_NUMBER = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern ASCII_LOWER = Pattern.compile("[a-z]");

    private static String foldChars(String s) {
        StringBuilder out = new StringBuilder();
        s.codePoints().forEach(c -> {
            if (c >= 0x0660 && c <= 0x0669) out.append((char) (48 + c - 0x0660));
            else if (c >= 0x06F0 && c <= 0x06F9) out.append((char) (48 + c - 0x06F0));
            else {
                String f = FOLD.get(c);
                if (f != null) out.append(f);
                else out.appendCodePoint(c);
            }
        });
        return out.toString();
    }

    private static boolean singleLetterOrLeet(String t) {
        if (cpCount(t) != 1) return false;
        int c = t.codePointAt(0);
        return isLetter(c) || LEET.containsKey(c);
    }

    private static String collapseRuns(String t) {
        StringBuilder out = new StringBuilder();
        int prev = -1;
        for (int ch : t.codePoints().toArray()) {
            if (ch != prev || isNumber(ch)) out.appendCodePoint(ch);
            prev = ch;
        }
        return out.toString();
    }

    private static String latinLeet(String t) {
        if (!ASCII_LOWER.matcher(t).find()) return t;
        StringBuilder out = new StringBuilder();
        t.codePoints().forEach(ch -> out.appendCodePoint(LEET.getOrDefault(ch, ch)));
        return out.toString();
    }

    private static String cleanToken(String t) {
        return collapseRuns(latinLeet(t));
    }

    /** The skeleton of a text: its normalized form and its tokens. */
    public record Skeleton(String text, List<String> tokens) {
    }

    /**
     * A "skeleton" for matching: same letter for the different ways people type Arabic, Sorani and Kurmanji letters, no accents or tatweel,
     * digits as ASCII, look-alike digits and @ $ in Latin words, repeated letters collapsed, spaced-out letters joined (q w e r). Apply it
     * to BOTH the word list and the text. Every token is cleaned BEFORE the spaced-out letters are joined and again after, so a doubled
     * letter inside a spaced-out word cannot slip through and a second call changes nothing.
     */
    public static Skeleton normalizeForMatch(String text) {
        String s = MARKS_RE.matcher(nfkd(text)).replaceAll("").toLowerCase(Locale.ROOT);
        s = foldChars(s);
        s = AT_IN_WORD.matcher(s).replaceAll("$1a");
        s = DOLLAR_IN_WORD.matcher(s).replaceAll("$1s");
        List<String> raw = new ArrayList<>();
        for (String part : NOT_LETTER_NUMBER.split(s)) if (!part.isEmpty()) raw.add(cleanToken(part));
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < raw.size(); ) {
            int j = i;
            while (j < raw.size() && singleLetterOrLeet(raw.get(j))) j++;
            if (j - i >= 3) {
                tokens.add(cleanToken(String.join("", raw.subList(i, j))));
                i = j;
            } else {
                tokens.add(raw.get(i));
                i++;
            }
        }
        return new Skeleton(String.join(" ", tokens), List.copyOf(tokens));
    }

    public record LexEntry(String term, String lang, String category, int severity, String match) {
    }

    public record LexHit(String term, String category, int severity) {
    }

    /** A phrase entry with its skeleton {@code key}. */
    public record PhraseEntry(LexEntry entry, String key) {
    }

    public record PreparedLexicon(Map<String, List<LexEntry>> words, Map<String, List<LexEntry>> prefixes, List<PhraseEntry> phrases, int size) {
    }

    public static final int MAX_LEXICON = 20000;

    private static boolean validEntry(LexEntry e) {
        return e != null && e.term() != null && e.lang() != null && e.category() != null && e.match() != null
                && (LANGS.contains(e.lang()) || e.lang().equals("any")) && LEX_CATEGORIES.contains(e.category())
                && e.severity() >= 1 && e.severity() <= 3 && LEX_MATCHES.contains(e.match());
    }

    /**
     * Check and normalize the word list. Same term + same match + same language with another category is a mistake and refused. The same
     * with another severity keeps the higher one.
     */
    public static Result<PreparedLexicon> prepareLexicon(List<LexEntry> entries) {
        if (entries == null || entries.size() > MAX_LEXICON) return fail("size");
        Map<String, List<LexEntry>> words = new LinkedHashMap<>(), prefixes = new LinkedHashMap<>();
        List<PhraseEntry> phrases = new ArrayList<>();
        Map<String, LexEntry> seen = new HashMap<>();
        for (LexEntry e : entries) {
            if (!validEntry(e)) return fail("entry");
            Skeleton sk = normalizeForMatch(e.term());
            String text = sk.text();
            if (e.match().equals("phrase") ? sk.tokens().size() < 2 : sk.tokens().size() != 1) return fail("tokens");
            if (e.match().equals("prefix") && cpCount(text) < 3) return fail("short_prefix");
            if (e.match().equals("word") && cpCount(text) < 2) return fail("short_word");
            String id = e.match() + "|" + e.lang() + "|" + text;
            LexEntry old = seen.get(id);
            LexEntry norm = new LexEntry(text, e.lang(), e.category(), e.severity(), e.match());
            if (old != null) {
                if (!old.category().equals(e.category())) return fail("conflict");
                if (old.severity() >= e.severity()) continue;
                if (e.match().equals("phrase")) {
                    for (int k = 0; k < phrases.size(); k++) {
                        PhraseEntry p = phrases.get(k);
                        if (p.key().equals(text) && p.entry().lang().equals(e.lang())) {
                            phrases.set(k, new PhraseEntry(norm, text));
                            break;
                        }
                    }
                    seen.put(id, norm);
                    continue;
                }
                List<LexEntry> list = (e.match().equals("word") ? words : prefixes).get(text);
                if (list != null) {
                    for (int k = 0; k < list.size(); k++) {
                        if (list.get(k).lang().equals(e.lang())) {
                            list.set(k, norm);
                            break;
                        }
                    }
                }
                seen.put(id, norm);
                continue;
            }
            seen.put(id, norm);
            if (e.match().equals("phrase")) phrases.add(new PhraseEntry(norm, text));
            else (e.match().equals("word") ? words : prefixes).computeIfAbsent(text, k -> new ArrayList<>()).add(norm);
        }
        return ok(new PreparedLexicon(words, prefixes, phrases, seen.size()));
    }

    /** Worst first: higher severity, then category, then term (UTF-16 order, like JavaScript's string comparison). */
    private static int worse(LexHit a, LexHit b) {
        if (a.severity() != b.severity()) return b.severity() - a.severity();
        int c = a.category().compareTo(b.category());
        if (c != 0) return c < 0 ? -1 : 1;
        c = a.term().compareTo(b.term());
        return c < 0 ? -1 : c > 0 ? 1 : 0;
    }

    private static boolean applies(LexEntry e, List<String> langs) {
        return e.lang().equals("any") || langs.contains(e.lang()) || langs.contains("unknown");
    }

    /**
     * Which listed words are in the text. Entries for other languages are ignored (a word can be rude in Arabic and ordinary in Kurdish).
     * Sorted, worst first, no repeats.
     */
    public static List<LexHit> matchLexicon(List<String> tokens, PreparedLexicon lex, List<String> langs) {
        Map<String, LexHit> found = new LinkedHashMap<>();
        java.util.function.Consumer<LexEntry> add = e -> found.put(e.category() + "|" + e.severity() + "|" + e.term(), new LexHit(e.term(), e.category(), e.severity()));
        for (String t : tokens) {
            for (LexEntry e : lex.words().getOrDefault(t, List.of())) if (applies(e, langs)) add.accept(e);
            int[] cp = t.codePoints().toArray();
            for (int k = 3; k <= cp.length; k++) {
                for (LexEntry e : lex.prefixes().getOrDefault(new String(cp, 0, k), List.of())) if (applies(e, langs)) add.accept(e);
            }
        }
        String hay = " " + String.join(" ", tokens) + " ";
        for (PhraseEntry p : lex.phrases()) if (applies(p.entry(), langs) && hay.contains(" " + p.key() + " ")) add.accept(p.entry());
        List<LexHit> out = new ArrayList<>(found.values());
        out.sort(TextMod::worse);
        return out;
    }

    // ───────────────────────── 4. the decision ─────────────────────────

    /** The score bands of one profile and coverage; {@code null} means the band is off. */
    public record Bands(Double nudge, Double limit, Double hold, Double block) {
    }

    /** Bands by profile, then by coverage. */
    public record Thresholds(Map<String, Map<String, Bands>> byProfile) {
        public Bands bands(String profile, String coverage) {
            Map<String, Bands> m = byProfile == null ? null : byProfile.get(profile);
            return m == null ? null : m.get(coverage);
        }
    }

    private static Bands band(Double nudge, Double limit, Double hold, Double block) {
        return new Bands(nudge, limit, hold, block);
    }

    private static final Bands NO = band(null, null, null, null);

    /** Starting numbers only. Calibrate each language on your own labelled set (BRIEF 5.6 and {@link #calibrate}). */
    public static final Thresholds DEFAULT_THRESHOLDS = new Thresholds(Map.of(
            "identity", Map.of("strong", band(null, null, 0.70, 0.90), "medium", band(null, null, 0.75, null), "none", NO),
            "public", Map.of("strong", band(0.60, 0.80, 0.92, 0.98), "medium", band(0.70, 0.85, 0.95, null), "none", NO),
            "private", Map.of("strong", band(0.75, 0.95, null, null), "medium", band(null, 0.97, null, null), "none", NO),
            "search", Map.of("strong", band(null, 0.80, null, null), "medium", band(null, 0.85, null, null), "none", NO)));

    /**
     * Every profile and coverage must have bands, and the bands that are on must rise strictly from nudge to block and stay at or below 1.
     * A value that is not a number (use NaN) is refused as {@code bands}.
     */
    public static Result<Thresholds> validateThresholds(Thresholds t) {
        for (String p : PROFILES) {
            for (String c : COVERAGES) {
                Bands b = t == null ? null : t.bands(p, c);
                if (b == null) return fail("missing");
                double prev = 0;
                for (Double v : new Double[]{b.nudge(), b.limit(), b.hold(), b.block()}) {
                    if (v == null) continue;
                    if (!(v <= 1) || v <= prev) return fail("bands");
                    prev = v;
                }
            }
        }
        return ok(t);
    }

    public static final List<String> GUARD_CATEGORIES = List.of("violence", "hate", "sexual", "minor_sexual", "self_harm", "harassment", "other");

    /** The second-opinion model's answer: verdict safe, controversial or unsafe, and its (mapped) categories. */
    public record Guard(String verdict, List<String> categories) {
    }

    public record TextSignals(String surface, String lang, Double score, List<LexHit> lexicon, Guard guard) {
        public TextSignals withGuard(Guard g) {
            return new TextSignals(surface, lang, score, lexicon, g);
        }
    }

    /**
     * What the server knows about the author and the text. {@code strikes} is a number so a wrong value (negative, fractional) from
     * outside reaches the same fail-open rule as in the original.
     */
    public record TextContext(boolean targeted, double strikes) {
        public TextContext(boolean targeted, int strikes) {
            this(targeted, (double) strikes);
        }
    }

    public record TextConfig(Thresholds thresholds, boolean guardAllUncovered, double guardFrom) {
    }

    public static final TextConfig DEFAULT_CONFIG = new TextConfig(DEFAULT_THRESHOLDS, true, 0.5);

    public static final List<String> REASONS = List.of("invalid_input", "bad_score", "no_score", "lexicon", "score", "targeted", "strikes", "identity_strict",
            "guard_unsafe", "guard_controversial", "guard_safe_lowered", "profile_cap", "minor_safety", "self_harm");

    /**
     * The one answer. {@code needGuard}: run the second-opinion model, then decide again with its answer. {@code rescan}: a signal was
     * missing, check this text again later in the background. {@code review}: put it in the human review queue.
     * {@code strike}: none, after_review or now. {@code supportCard}: show the care card to the author (never a punishment).
     * {@code messageKey}: what the author is told (a locale key) or null.
     */
    public record TextDecision(String action, List<String> reasons, boolean needGuard, boolean rescan, boolean review, boolean appealable,
                               String strike, boolean supportCard, String messageKey) {
        public TextDecision withRescan(boolean value) {
            return new TextDecision(action, reasons, needGuard, value, review, appealable, strike, supportCard, messageKey);
        }
    }

    private static final int NUDGE = 1, LIMIT = 2, HOLD = 3, BLOCK = 4, ESCALATE = 5;
    private static final Map<String, int[]> LEX_LEVEL = Map.of(
            "threat", new int[]{HOLD, BLOCK, BLOCK}, "hate", new int[]{NUDGE, HOLD, BLOCK}, "harassment", new int[]{NUDGE, LIMIT, HOLD},
            "sexual", new int[]{NUDGE, LIMIT, HOLD}, "profanity", new int[]{NUDGE, NUDGE, LIMIT});
    private static final Set<String> TARGET_UP = Set.of("harassment", "profanity", "hate");
    private static final Map<String, Integer> PROFILE_CAP = Map.of("identity", BLOCK, "public", BLOCK, "private", LIMIT, "search", LIMIT);

    static int levelFromScore(Double score, Bands b) {
        if (score == null) return 0;
        if (b.block() != null && score >= b.block()) return BLOCK;
        if (b.hold() != null && score >= b.hold()) return HOLD;
        if (b.limit() != null && score >= b.limit()) return LIMIT;
        if (b.nudge() != null && score >= b.nudge()) return NUDGE;
        return 0;
    }

    private static boolean anyHit(List<LexHit> hits, java.util.function.Predicate<LexHit> p) {
        for (LexHit h : hits) if (p.test(h)) return true;
        return false;
    }

    /**
     * One decision. Fail open: a wrong or missing signal never blocks anybody (the text is allowed and checked again later), except what the
     * word list or the guard clearly says.
     */
    public static TextDecision decideText(TextSignals sig, TextContext ctx, TextConfig cfg) {
        if (sig == null || ctx == null || sig.surface() == null || sig.lang() == null || !SURFACES.contains(sig.surface()) || !LANGS.contains(sig.lang())
                || !Double.isFinite(ctx.strikes()) || ctx.strikes() != Math.rint(ctx.strikes()) || ctx.strikes() < 0) {
            return new TextDecision("allow", List.of("invalid_input"), false, true, false, false, "none", false, null);
        }
        String profile = PROFILE_OF.get(sig.surface()), cov = COVERAGE.get(sig.lang());
        Bands bands = cfg.thresholds().bands(profile, cov);
        List<String> reasons = new ArrayList<>();
        boolean rescan = false;
        Double score = sig.score();
        if (score != null && (!Double.isFinite(score) || score < 0 || score > 1)) {
            score = null;
            reasons.add("bad_score");
            rescan = true;
        } else if (score == null) {
            reasons.add("no_score");
            rescan = true;
        }
        if (profile.equals("search")) rescan = false;
        Guard guard = sig.guard();
        List<LexHit> lexicon = sig.lexicon() == null ? List.of() : sig.lexicon();
        List<String> guardCats = new ArrayList<>();
        if (guard != null) for (String c : guard.categories()) if (!c.equals("self_harm")) guardCats.add(c);
        boolean supportCard = anyHit(lexicon, h -> h.category().equals("self_harm")) || (guard != null && guard.categories().contains("self_harm"));
        if (supportCard) reasons.add("self_harm");

        // child safety: always the strongest answer
        if (anyHit(lexicon, h -> h.category().equals("minor_sexual")) || (guard != null && guard.verdict().equals("unsafe") && guard.categories().contains("minor_sexual"))) {
            List<String> r = new ArrayList<>(reasons);
            r.add("minor_safety");
            return new TextDecision("escalate", List.copyOf(r), false, false, true, false, "now", supportCard, "mod.block");
        }

        // the word list
        int lexLevel = 0;
        boolean lexSerious = false, sev3 = false;
        for (LexHit h : lexicon) {
            if (h.category().equals("self_harm") || h.category().equals("minor_sexual")) continue;
            int l = LEX_LEVEL.get(h.category())[h.severity() - 1];
            if (ctx.targeted() && TARGET_UP.contains(h.category()) && l < BLOCK) {
                l += 1;
                if (!reasons.contains("targeted")) reasons.add("targeted");
            }
            if (l > lexLevel) lexLevel = l;
            if (h.severity() >= 2 && (h.category().equals("threat") || h.category().equals("hate"))) lexSerious = true;
            if (h.severity() == 3 && (h.category().equals("threat") || h.category().equals("hate"))) sev3 = true;
        }
        if (lexLevel > 0) reasons.add("lexicon");
        if (profile.equals("identity") && anyHit(lexicon, h -> !h.category().equals("self_harm") && !h.category().equals("minor_sexual"))) {
            if (lexLevel < BLOCK) lexLevel = BLOCK;
            reasons.add("identity_strict");
        }

        // the model score, then the second opinion
        int scoreLevel = levelFromScore(score, bands);
        int guardFloor = 0;
        if (guard != null) {
            if (guard.verdict().equals("safe")) {
                if (scoreLevel > 0) {
                    scoreLevel -= 1;
                    reasons.add("guard_safe_lowered");
                }
            } else if (guard.verdict().equals("unsafe") && !(!guard.categories().isEmpty() && guardCats.isEmpty())) {
                guardFloor = HOLD;   // the second model alone never blocks: it sends the text to a person
                if (scoreLevel > 0 && scoreLevel < BLOCK) scoreLevel += 1;
                reasons.add("guard_unsafe");
            } else if (guard.verdict().equals("controversial")) {
                guardFloor = NUDGE;
                reasons.add("guard_controversial");
            }
        }
        if (scoreLevel > 0) reasons.add("score");

        int level = Math.max(lexLevel, Math.max(scoreLevel, guardFloor));
        if (ctx.strikes() >= 3 && level >= NUDGE && level < BLOCK) {
            level += 1;
            reasons.add("strikes");
        }
        int cap = PROFILE_CAP.get(profile);
        if (level > cap) {
            level = cap;
            reasons.add("profile_cap");
        }
        String action = ACTIONS.get(level);

        // should the second-opinion model be asked?
        boolean needGuard = false;
        if (guard == null && !profile.equals("search")) {
            boolean realHits = anyHit(lexicon, h -> !h.category().equals("self_harm"));
            if (cov.equals("none")) {
                needGuard = (cfg.guardAllUncovered() && !profile.equals("private")) || realHits || (score != null && score >= cfg.guardFrom());
            } else {
                needGuard = (scoreLevel >= LIMIT && scoreLevel <= HOLD && lexLevel < BLOCK)
                        || (lexLevel >= HOLD && lexLevel < BLOCK && score != null && scoreLevel < LIMIT);
            }
        }
        boolean review = level >= HOLD || (level >= LIMIT && (!cov.equals("strong") || lexSerious));
        String strike = level >= BLOCK && !profile.equals("identity") ? (sev3 ? "now" : "after_review") : level == HOLD ? "after_review" : "none";
        String messageKey = profile.equals("search") || level == 0 ? null
                : level == NUDGE ? "mod.nudge" : level == LIMIT ? "mod.limited" : level == HOLD ? "mod.hold" : profile.equals("identity") ? "mod.blockName" : "mod.block";
        return new TextDecision(action, List.copyOf(reasons), needGuard, rescan, review, level >= LIMIT, strike, supportCard, messageKey);
    }

    public static TextDecision decideText(TextSignals sig, TextContext ctx) {
        return decideText(sig, ctx, DEFAULT_CONFIG);
    }

    // ───────────────────────── 5. measuring and calibrating (offline, on your own labelled set) ─────────────────────────

    public record Sample(double score, boolean toxic) {
    }

    public record Evaluation(int tp, int fp, int fn, int tn, Double precision, Double recall, Double f1, Double fpr) {
    }

    private static Double ratio(int a, int b) {
        return b == 0 ? null : (double) a / b;
    }

    /** Flag everything with score at or above the threshold, and count. {@code fpr} is the share of harmless texts that were flagged. */
    public static Evaluation evaluate(List<Sample> samples, double threshold) {
        int tp = 0, fp = 0, fn = 0, tn = 0;
        for (Sample s : samples) {
            boolean flag = s.score() >= threshold;
            if (flag && s.toxic()) tp++;
            else if (flag) fp++;
            else if (s.toxic()) fn++;
            else tn++;
        }
        Double precision = ratio(tp, tp + fp), recall = ratio(tp, tp + fn);
        Double f1 = precision == null || recall == null || precision + recall == 0 ? null : (2 * precision * recall) / (precision + recall);
        return new Evaluation(tp, fp, fn, tn, precision, recall, f1, ratio(fp, fp + tn));
    }

    public record Calibration(double threshold, double precision, Double recall, int flagged) {
    }

    /**
     * The LOWEST threshold that still reaches the wanted precision with at least {@code minPositives} correct flags. Lower means more
     * caught. {@code minPositives} is a number so a fractional value is refused like in the original ({@code bad_target}).
     */
    public static Result<Calibration> calibrate(List<Sample> samples, double targetPrecision, double minPositives) {
        if (samples == null || samples.isEmpty()) return fail("no_samples");
        if (!(targetPrecision > 0 && targetPrecision <= 1) || !Double.isFinite(minPositives) || minPositives != Math.rint(minPositives) || minPositives < 1) return fail("bad_target");
        for (Sample s : samples) if (!(s.score() >= 0 && s.score() <= 1)) return fail("bad_score");
        List<Sample> sorted = new ArrayList<>(samples);
        sorted.sort((a, b) -> {
            double d = b.score() - a.score();
            return d < 0 ? -1 : d > 0 ? 1 : 0;
        });
        int totalToxic = 0;
        for (Sample s : sorted) if (s.toxic()) totalToxic++;
        int tp = 0, fp = 0;
        Calibration best = null;
        for (int i = 0; i < sorted.size(); ) {
            double v = sorted.get(i).score();
            while (i < sorted.size() && sorted.get(i).score() == v) {
                if (sorted.get(i).toxic()) tp++;
                else fp++;
                i++;
            }
            double precision = (double) tp / (tp + fp);
            if (precision >= targetPrecision && tp >= minPositives) best = new Calibration(v, precision, ratio(tp, totalToxic), tp + fp);
        }
        return best != null ? ok(best) : fail("no_threshold");
    }
}
