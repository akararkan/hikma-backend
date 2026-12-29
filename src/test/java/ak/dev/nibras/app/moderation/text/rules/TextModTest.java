package ak.dev.nibras.app.moderation.text.rules;

import ak.dev.nibras.app.moderation.text.rules.TextMod.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The 43 behaviours of docs/moderation/code/textmod.test.ts (BRIEF Appendix B), in the same order, for the Java port. Golden.json covers
 * the 5,612 decisions; these tests state the rules in words and cover edges the golden file does not (each hidden character on its own,
 * random texts, mutations of the thresholds). Only harmless placeholder words are used: no real insult, slur or threat is written here.
 * (The JavaScript-only cases, such as a score that is a string or an entry that is a number, cannot be written in Java and are dropped.)
 */
class TextModTest {

    // ───────────────────────── helpers ─────────────────────────

    private static <T> T val(Result<T> r) {
        assertThat(r.ok()).as(String.valueOf(r)).isTrue();
        return r.value();
    }

    private static <T> String code(Result<T> r) {
        assertThat(r.ok()).as(String.valueOf(r)).isFalse();
        return r.code();
    }

    private static String cp(int c) {
        return new String(Character.toChars(c));
    }

    private static int cpCount(String s) {
        return s.codePointCount(0, s.length());
    }

    private static List<Integer> range(int a, int b) {
        return IntStream.rangeClosed(a, b).boxed().collect(Collectors.toList());
    }

    private static boolean jsSpace(int c) {
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0xA0 || c == 0x1680
                || (c >= 0x2000 && c <= 0x200A) || c == 0x2028 || c == 0x2029 || c == 0x202F || c == 0x205F || c == 0x3000 || c == 0xFEFF;
    }

    private static String noSpaces(String s) {
        StringBuilder b = new StringBuilder();
        s.codePoints().filter(c -> !jsSpace(c)).forEach(b::appendCodePoint);
        return b.toString();
    }

    /** The same linear congruential generator as the TypeScript tests. */
    private static final class Rng {
        private int seed;

        Rng(int seed) {
            this.seed = seed;
        }

        double next() {
            seed = seed * 1664525 + 1013904223;
            return Integer.toUnsignedLong(seed) / 4294967296.0;
        }
    }

    private static LexEntry e(String term, String category, int severity) {
        return new LexEntry(term, "any", category, severity, "word");
    }

    private static LexEntry e(String term, String category, int severity, String lang) {
        return new LexEntry(term, lang, category, severity, "word");
    }

    private static LexEntry e(String term, String category, int severity, String lang, String match) {
        return new LexEntry(term, lang, category, severity, match);
    }

    private static LexHit hit(String category) {
        return new LexHit("placeholder", category, 1);
    }

    private static LexHit hit(String category, int severity) {
        return new LexHit("placeholder", category, severity);
    }

    private static LexHit hit(String category, int severity, String term) {
        return new LexHit(term, category, severity);
    }

    private static Guard guard(String verdict, String... categories) {
        return new Guard(verdict, List.of(categories));
    }

    private static List<LexHit> hits(LexHit... h) {
        return List.of(h);
    }

    /** Signals and context with the defaults of the TypeScript tests: a comment in English with a harmless score. */
    private static final class B {
        String surface = "comment", lang = "en";
        Double score = 0.1;
        List<LexHit> lexicon = List.of();
        Guard guard = null;
        boolean targeted = false;
        double strikes = 0;

        B surface(String v) {
            surface = v;
            return this;
        }

        B lang(String v) {
            lang = v;
            return this;
        }

        B score(Double v) {
            score = v;
            return this;
        }

        B lex(LexHit... v) {
            lexicon = List.of(v);
            return this;
        }

        B guard(Guard v) {
            guard = v;
            return this;
        }

        B targeted() {
            targeted = true;
            return this;
        }

        B strikes(double v) {
            strikes = v;
            return this;
        }

        TextDecision d() {
            return TextMod.decideText(new TextSignals(surface, lang, score, lexicon, guard), new TextContext(targeted, strikes));
        }

        TextDecision d(TextConfig cfg) {
            return TextMod.decideText(new TextSignals(surface, lang, score, lexicon, guard), new TextContext(targeted, strikes), cfg);
        }

        String act() {
            return d().action();
        }
    }

    private static B b() {
        return new B();
    }

    private static List<String> actsByScore(String surface, String lang, double... scores) {
        List<String> out = new ArrayList<>();
        for (double s : scores) out.add(b().surface(surface).lang(lang).score(s).act());
        return out;
    }

    private static List<String> actsBySeverity(String category, boolean targeted) {
        List<String> out = new ArrayList<>();
        for (int s = 1; s <= 3; s++) {
            B x = b().lex(hit(category, s));
            if (targeted) x.targeted();
            out.add(x.act());
        }
        return out;
    }

    private static Thresholds copy(Thresholds t) {
        Map<String, Map<String, Bands>> m = new LinkedHashMap<>();
        t.byProfile().forEach((p, inner) -> m.put(p, new LinkedHashMap<>(inner)));
        return new Thresholds(m);
    }

    private static Thresholds put(String profile, String cov, Bands bands) {
        Thresholds t = copy(TextMod.DEFAULT_THRESHOLDS);
        t.byProfile().get(profile).put(cov, bands);
        return t;
    }

    private static Thresholds publicStrong(Double nudge, Double limit, Double hold, Double block) {
        return put("public", "strong", new Bands(nudge, limit, hold, block));
    }

    private static List<String> d2(B x) {
        TextDecision d = x.d();
        return List.of(d.action(), String.valueOf(d.review()), String.valueOf(d.appealable()), d.strike(), String.valueOf(d.messageKey()));
    }

    private static List<String> row(String action, boolean review, boolean appealable, String strike, String key) {
        return List.of(action, String.valueOf(review), String.valueOf(appealable), strike, String.valueOf(key));
    }

    // ───────────────────────── preparing the text ─────────────────────────

    @Test
    void prepareText_hiddenCharactersGoSpacesAndLinesAreTidiedLengthCountsCodePoints() {
        assertThat(code(TextMod.prepareText(5))).isEqualTo("not_text");
        assertThat(code(TextMod.prepareText(null))).isEqualTo("not_text");
        assertThat(code(TextMod.prepareText(""))).isEqualTo("empty");
        assertThat(code(TextMod.prepareText(" \u200B \t\n "))).isEqualTo("empty");
        assertThat(val(TextMod.prepareText("a\u200Bb\u202Ec\u2066d\uFEFFe\u00ADf"))).isEqualTo("abcdef");
        assertThat(val(TextMod.prepareText("a\u00A0\u00A0 b\u3000c\td"))).isEqualTo("a b c d");
        assertThat(val(TextMod.prepareText("a\r\nb\rc" + cp(0x2028) + "d"))).isEqualTo("a\nb\nc\nd");
        assertThat(val(TextMod.prepareText("a\n\n\n\nb \n c"))).isEqualTo("a\n\nb\nc");
        assertThat(val(TextMod.prepareText("x\u0000y\u0007z\u007Fw\u000Bv"))).isEqualTo("x y z w v");
        assertThat(val(TextMod.prepareText("e\u0301"))).as("one Unicode form (NFC)").isEqualTo("\u00E9");
        assertThat(code(TextMod.prepareText("a".repeat(TextMod.MAX_TEXT_CHARS + 1)))).isEqualTo("too_long");
        assertThat(val(TextMod.prepareText("a".repeat(TextMod.MAX_TEXT_CHARS))).length()).isEqualTo(TextMod.MAX_TEXT_CHARS);
        assertThat(val(TextMod.prepareText("\uD83D\uDE00".repeat(TextMod.MAX_TEXT_CHARS))).length()).as("an emoji is one code point").isEqualTo(TextMod.MAX_TEXT_CHARS * 2);
        assertThat(code(TextMod.prepareText("\uD83D\uDE00".repeat(TextMod.MAX_TEXT_CHARS + 1)))).isEqualTo("too_long");
        assertThat(TextMod.MAX_TEXT_CHARS).isEqualTo(6000);
    }

    // ───────────────────────── chunks ─────────────────────────

    @Test
    void chunkText_shortTextIsOnePieceLongTextIsCutAtSpacesAndSentenceMarks() {
        assertThat(TextMod.chunkText("")).isEmpty();
        assertThat(TextMod.chunkText("hello world")).containsExactly("hello world");
        assertThat(TextMod.chunkText("a".repeat(2500)).stream().map(String::length)).containsExactly(1000, 1000, 500);
        String words = ("word ".repeat(300)).trim();
        List<String> c = TextMod.chunkText(words);
        assertThat(c).hasSize(2);
        assertThat(c.get(0)).endsWith("word");
        assertThat(String.join(" ", c)).isEqualTo(words);
        assertThat(TextMod.chunkText("x".repeat(700) + ". " + "y".repeat(700))).containsExactly("x".repeat(700) + ".", "y".repeat(700));
        assertThat(TextMod.chunkText("x".repeat(700) + "\u060C" + "y".repeat(700)).stream().map(String::length)).containsExactly(701, 700);
        assertThat(TextMod.chunkText("\n".repeat(5) + "x")).hasSize(1);
    }

    @Test
    void chunkText_upTo6000CodePointsAreAlwaysFullyCovered() {
        Rng r = new Rng(7);
        String[] alphabet = {"a", "b", " ", " ", "\n", ".", "\u0645", "\u06C6", "\uD83D\uDE00", "\u060C", "x"};
        for (int t = 0; t < 300; t++) {
            int n = 1 + (int) Math.floor(r.next() * (TextMod.MAX_TEXT_CHARS - 1));
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < n; i++) s.append(alphabet[(int) Math.floor(r.next() * alphabet.length)]);
            String prepared = val(TextMod.prepareText(s + "q"));
            List<String> chunks = TextMod.chunkText(prepared);
            assertThat(noSpaces(String.join("", chunks))).as("nothing lost").isEqualTo(noSpaces(prepared));
            assertThat(chunks.size()).isLessThanOrEqualTo(TextMod.MAX_CHUNKS);
            for (String ch : chunks) assertThat(cpCount(ch)).isLessThanOrEqualTo(TextMod.CHUNK_CHARS);
        }
        // the worst shape: a space only just past the minimum length, every time
        String worst = ("a".repeat(TextMod.CHUNK_MIN) + " ").repeat(TextMod.MAX_TEXT_CHARS / (TextMod.CHUNK_MIN + 1)) + "z".repeat(TextMod.MAX_TEXT_CHARS % (TextMod.CHUNK_MIN + 1));
        List<String> w = TextMod.chunkText(worst);
        assertThat(noSpaces(String.join("", w))).isEqualTo(noSpaces(worst));
        assertThat(w.size()).isLessThanOrEqualTo(TextMod.MAX_CHUNKS);
        assertThat(List.of(TextMod.CHUNK_CHARS, TextMod.CHUNK_MIN, TextMod.MAX_CHUNKS)).containsExactly(1000, 600, 10);
    }

    @Test
    void combineChunks_theHighestScoreAndWhetherEveryPieceWasScored() {
        assertThat(TextMod.combineChunks(List.of(0.2, 0.9, 0.5))).isEqualTo(new Combined(0.9, true));
        assertThat(TextMod.combineChunks(java.util.Arrays.asList(0.2, null, 0.5))).isEqualTo(new Combined(0.5, false));
        assertThat(TextMod.combineChunks(java.util.Arrays.asList(null, null))).isEqualTo(new Combined(null, false));
        assertThat(TextMod.combineChunks(List.of())).isEqualTo(new Combined(null, false));
        assertThat(TextMod.combineChunks(List.of(Double.NaN, 1.5, -0.1, 0.0))).isEqualTo(new Combined(0.0, false));
        assertThat(TextMod.combineChunks(List.of(0.0, 1.0))).isEqualTo(new Combined(1.0, true));
        assertThat(TextMod.combineChunks(List.of(Double.POSITIVE_INFINITY, 0.3))).isEqualTo(new Combined(0.3, false));
    }

    // ───────────────────────── language ─────────────────────────

    @Test
    void detectLanguage_englishArabicSoraniKurmanjiOthersTooShort() {
        assertThat(TextMod.detectLanguage("You are very kind to me and the others").lang()).isEqualTo("en");
        assertThat(TextMod.detectLanguage("hello there friend").lang()).isEqualTo("en");
        assertThat(TextMod.detectLanguage("\u0645\u0631\u062D\u0628\u0627 \u0643\u064A\u0641 \u062D\u0627\u0644\u0643").lang()).isEqualTo("ar");
        assertThat(TextMod.detectLanguage("\u0645\u0631\u062D\u0628\u0627 \u0628\u0627\u0644\u0639\u0627\u0644\u0645").lang()).isEqualTo("ar");
        String sorani = "\u0626\u06D5\u0645\u0695\u06C6 \u0647\u06D5\u0648\u0627 \u0632\u06C6\u0631 \u062E\u06C6\u0634\u06D5";
        assertThat(TextMod.detectLanguage(sorani).lang()).isEqualTo("ckb");
        assertThat(TextMod.detectLanguage(sorani).confidence()).isEqualTo(0.95);
        assertThat(TextMod.detectLanguage("Ez \u00EEro ba\u015F im \u00FB tu \u00E7awa y\u00EE").lang()).isEqualTo("kmr");
        assertThat(TextMod.detectLanguage("ez tu ew em").lang()).isEqualTo("kmr");
        assertThat(TextMod.detectLanguage("Bug\u00FCn hava \u00E7ok g\u00FCzel \u011F").lang()).isEqualTo("other");
        assertThat(TextMod.detectLanguage("\u041F\u0440\u0438\u0432\u0435\u0442 \u043C\u0438\u0440 \u0432\u0441\u0435\u043C").lang()).isEqualTo("other");
        assertThat(TextMod.detectLanguage("\u0686\u0637\u0648\u0631 \u0647\u0633\u062A\u06CC").lang()).as("Persian-like letters without Kurdish or Arabic-only letters").isEqualTo("other");
        assertThat(TextMod.detectLanguage("ab")).isEqualTo(new Detected("unknown", List.of("unknown"), 0));
        assertThat(TextMod.detectLanguage("").lang()).isEqualTo("unknown");
        assertThat(TextMod.detectLanguage("123 !!! ???").lang()).isEqualTo("unknown");
        Detected mixed = TextMod.detectLanguage("\u0626\u06D5\u0645\u0695\u06C6 \u0647\u06D5\u0648\u0627 \u062E\u06C6\u0634\u06D5 but you are late");
        assertThat(mixed.lang()).isIn("ckb", "en");
        assertThat(mixed.langs()).containsExactlyInAnyOrder("ckb", "en");
        assertThat(TextMod.detectLanguage("hello there friend and more words").langs()).containsExactly("en");
    }

    // ───────────────────────── skeleton for matching ─────────────────────────

    private static String n(String t) {
        return TextMod.normalizeForMatch(t).text();
    }

    @Test
    void normalizeForMatch_theDifferentWaysOfTypingArabicSoraniAndKurmanjiLettersMeet() {
        assertThat(n("\u0643\u062A\u0627\u0628")).isEqualTo(n("\u06A9\u062A\u0627\u0628"));
        assertThat(n("\u0633\u064A\u0628")).isEqualTo(n("\u0633\u06CC\u0628"));
        assertThat(n("\u0633\u0649\u0628")).isEqualTo(n("\u0633\u06CC\u0628"));
        assertThat(n("\u0633\u06CE\u0628")).isEqualTo(n("\u0633\u06CC\u0628"));
        assertThat(n("\u062E\u06C6\u0634")).isEqualTo(n("\u062E\u0648\u0634"));
        assertThat(n("\u062E\u0624\u0634")).isEqualTo(n("\u062E\u0648\u0634"));
        assertThat(n("\u0647\u06D5\u0648\u0627")).isEqualTo(n("\u0647\u0647\u0648\u0627"));
        assertThat(n("\u062C\u0645\u064A\u0644\u0629")).isEqualTo(n("\u062C\u0645\u06CC\u0644\u0647"));
        assertThat(n("\u0695\u06C6\u0698")).isEqualTo(n("\u0631\u0648\u0698"));
        assertThat(n("\u06B5\u0627")).isEqualTo(n("\u0644\u0627"));
        assertThat(n("\u0643\u0640\u0640\u062A\u0627\u0628")).as("tatweel").isEqualTo(n("\u0643\u062A\u0627\u0628"));
        assertThat(n("\u0643\u064E\u062A\u064E\u0627\u0628\u064C")).as("vowel marks").isEqualTo(n("\u0643\u062A\u0627\u0628"));
        assertThat(n("\u0623\u062D\u0645\u062F")).isEqualTo(n("\u0627\u062D\u0645\u062F"));
        assertThat(n("\u0625\u0628\u0631")).isEqualTo(n("\u0627\u0628\u0631"));
        assertThat(n("\u0622\u0645")).isEqualTo(n("\u0627\u0645"));
        assertThat(n("\u0626\u06D5")).isEqualTo(n("\u06CC\u0647"));
        assertThat(n("\u0661\u0662\u0663")).isEqualTo("123");
        assertThat(n("\u06F4\u06F5")).isEqualTo("45");
        assertThat(n("\u015E\u00EAr \u00EE\u00FB")).isEqualTo("ser iu");
        assertThat(n("\u00C7AWA")).isEqualTo("cawa");
        assertThat(n("\u0644\u0627")).as("a presentation form is the same letters").isEqualTo(n("\uFEFB"));
    }

    @Test
    void normalizeForMatch_lookAlikeDigitsAtDollarRepeatedAndSpacedOutLettersLatin() {
        assertThat(n("b4d")).isEqualTo("bad");
        assertThat(n("b@d")).isEqualTo("bad");
        assertThat(n("ca$h")).isEqualTo("cash");
        assertThat(n("t3st")).isEqualTo("test");
        assertThat(n("h0t 1t")).isEqualTo("hot it");
        assertThat(n("baaaad")).isEqualTo("bad");
        assertThat(n("BAAD")).isEqualTo("bad");
        assertThat(n("good")).isEqualTo("god");
        assertThat(n("b a d")).isEqualTo("bad");
        assertThat(n("b aa d")).as("a doubled letter inside the spaced-out word").isEqualTo("bad");
        assertThat(n("q ww e rr")).isEqualTo("qwer");
        assertThat(n("b 4 d")).isEqualTo("bad");
        assertThat(n("b.a.d.x")).isEqualTo("badx");
        assertThat(n("b-a-d")).isEqualTo("bad");
        assertThat(n("a b")).isEqualTo("a b");
        assertThat(n("the b a d one")).isEqualTo("the bad one");
        assertThat(n("100")).isEqualTo("100");
        assertThat(n("1000")).as("digits are not collapsed").isEqualTo("1000");
        assertThat(n("1 2 3")).as("digits that are not look-alikes are left alone").isEqualTo("1 2 3");
        assertThat(TextMod.normalizeForMatch("hello, world!! (again)").tokens()).containsExactly("helo", "world", "again");
        assertThat(TextMod.normalizeForMatch("@name said hi").tokens()).containsExactly("name", "said", "hi");
        assertThat(TextMod.normalizeForMatch("").tokens()).isEmpty();
        assertThat(TextMod.normalizeForMatch("!!! ???").tokens()).isEmpty();
        assertThat(n("mp3")).isEqualTo("mpe");
        assertThat(n("a\u200Bb")).isEqualTo("a b");
    }

    @Test
    void normalizeForMatch_theResultIsStableOnRandomText() {
        Rng r = new Rng(11);
        String[] alphabet = {"a", "b", "A", "x", "4", "3", "1", "0", "@", "$", " ", ".", "-", "\u0643", "\u06A9", "\u064A", "\u06CC", "\u06C6", "\u0648", "\u0640", "\u064B", "\u0661", "\u00EA", "\u015F", "\u0647", "\u06D5", "\u0629", "\uFEFB", "\uD83D\uDE00"};
        for (int t = 0; t < 400; t++) {
            StringBuilder s = new StringBuilder();
            int len = 1 + (int) Math.floor(r.next() * 30);
            for (int i = 0; i < len; i++) s.append(alphabet[(int) Math.floor(r.next() * alphabet.length)]);
            String once = n(s.toString());
            assertThat(n(once)).as(s.toString()).isEqualTo(once);
        }
    }

    // ───────────────────────── the word list ─────────────────────────

    private static List<LexHit> match(PreparedLexicon lex, String text, String... langs) {
        return TextMod.matchLexicon(TextMod.normalizeForMatch(text).tokens(), lex, List.of(langs));
    }

    private static List<String> m(PreparedLexicon lex, String text, String... langs) {
        return match(lex, text, langs.length == 0 ? new String[]{"en"} : langs).stream().map(h -> h.category() + ":" + h.severity() + ":" + h.term()).collect(Collectors.toList());
    }

    @Test
    void prepareLexicon_checksEveryEntryAndJoinsDuplicates() {
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha", "profanity", 1), e("beta gamma", "harassment", 2, "en", "phrase"), e("delt", "hate", 3, "ckb", "prefix")))).size()).isEqualTo(3);
        for (LexEntry bad : List.of(e("x", "profanity", 1), e("ab", "nothing", 1), e("ab", "profanity", 4), e("ab", "profanity", 1, "xx"), e("ab", "profanity", 1, "any", "regex"),
                e("two words", "profanity", 1, "any", "word"), e("single", "profanity", 1, "any", "phrase"), e("ab", "profanity", 1, "any", "prefix"), e("!!!", "profanity", 1))) {
            assertThat(TextMod.prepareLexicon(List.of(bad)).ok()).as(bad.toString()).isFalse();
        }
        assertThat(code(TextMod.prepareLexicon(List.of(e("alpha", "profanity", 1), e("alpha", "hate", 1))))).isEqualTo("conflict");
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha", "profanity", 1), e("alpha", "profanity", 3)))).size()).isEqualTo(1);
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha", "hate", 1, "ckb"), e("alpha", "hate", 1, "ar")))).size()).as("same word, two languages").isEqualTo(2);
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha", "profanity", 1), e("alpha", "profanity", 1, "any", "prefix")))).size()).as("same word, two match kinds").isEqualTo(2);
        PreparedLexicon dup = val(TextMod.prepareLexicon(List.of(e("\u0643\u062A\u0627\u0628", "profanity", 1), e("\u06A9\u062A\u0627\u0628", "profanity", 2))));
        assertThat(dup.size()).as("two spellings of one skeleton").isEqualTo(1);
        assertThat(TextMod.matchLexicon(List.of("\u06A9\u062A\u0627\u0628"), dup, List.of("ckb")).get(0).severity()).as("the higher severity wins").isEqualTo(2);
        List<LexEntry> many = new ArrayList<>();
        for (int i = 0; i <= TextMod.MAX_LEXICON; i++) many.add(e("w" + "aaa" + (char) (97 + (i % 26)), "profanity", 1));
        assertThat(code(TextMod.prepareLexicon(many))).isEqualTo("size");
        assertThat(code(TextMod.prepareLexicon(null))).isEqualTo("size");
        PreparedLexicon up = val(TextMod.prepareLexicon(List.of(e("b c", "profanity", 1, "any", "phrase"), e("b c", "profanity", 2, "any", "phrase"))));
        assertThat(up.phrases()).hasSize(1);
        assertThat(up.phrases().get(0).entry().severity()).isEqualTo(2);
    }

    @Test
    void matchLexicon_wholeWordsWordStartsPhrasesAndTheLanguageOfEachEntry() {
        PreparedLexicon lex = val(TextMod.prepareLexicon(List.of(
                e("alpha", "profanity", 1), e("delt", "hate", 2, "any", "prefix"), e("beta gamma", "harassment", 2, "any", "phrase"),
                e("kurdonly", "harassment", 2, "ckb"), e("arabonly", "harassment", 2, "ar"), e("engonly", "sexual", 1, "en"))));
        assertThat(m(lex, "this is alpha")).containsExactly("profanity:1:alpha");
        assertThat(m(lex, "alphas are here")).as("a word is a whole word").isEmpty();
        assertThat(m(lex, "xalpha")).isEmpty();
        assertThat(m(lex, "deltas")).containsExactly("hate:2:delt");
        assertThat(m(lex, "delt")).containsExactly("hate:2:delt");
        assertThat(m(lex, "de")).isEmpty();
        assertThat(m(lex, "xdelt")).isEmpty();
        assertThat(m(lex, "beta gamma")).containsExactly("harassment:2:beta gama");
        assertThat(m(lex, "see beta gamma now")).containsExactly("harassment:2:beta gama");
        assertThat(m(lex, "beta  GAMMA!")).containsExactly("harassment:2:beta gama");
        assertThat(m(lex, "beta omega gamma")).isEmpty();
        assertThat(m(lex, "betas gamma")).isEmpty();
        assertThat(m(lex, "beta gammas")).isEmpty();
        assertThat(m(lex, "kurdonly engonly arabonly", "en")).containsExactly("sexual:1:engonly");
        assertThat(m(lex, "kurdonly engonly arabonly", "ckb")).containsExactly("harassment:2:kurdonly");
        assertThat(m(lex, "kurdonly engonly arabonly", "ckb", "en")).containsExactly("harassment:2:kurdonly", "sexual:1:engonly");
        assertThat(m(lex, "kurdonly engonly arabonly", "unknown")).containsExactly("harassment:2:arabonly", "harassment:2:kurdonly", "sexual:1:engonly");
        assertThat(m(lex, "alpha alpha ALPHA")).as("no repeats").containsExactly("profanity:1:alpha");
        assertThat(m(lex, "alpha delt beta gamma")).as("worst first, then by category and word").containsExactly("harassment:2:beta gama", "hate:2:delt", "profanity:1:alpha");
        assertThat(m(lex, "4lpha")).containsExactly("profanity:1:alpha");
        assertThat(m(lex, "a l p h a")).containsExactly("profanity:1:alpha");
        assertThat(m(lex, "alphaaa")).containsExactly("profanity:1:alpha");
        assertThat(m(lex, "ALPH\u00C0")).containsExactly("profanity:1:alpha");
    }

    @Test
    void matchLexicon_kurdishAndArabicSpellingsMeetAndAWordFineInOneLanguageIsNotFlaggedInAnother() {
        PreparedLexicon lex = val(TextMod.prepareLexicon(List.of(e("\u0633\u06CC\u0628", "profanity", 1, "ckb"), e("\u06A9\u0648\u0632", "profanity", 2, "ar"))));   // placeholders: "apple" and "jug"
        assertThat(match(lex, "\u0633\u064A\u0628", "ckb")).hasSize(1);
        assertThat(match(lex, "\u0633\u0640\u064A\u0628", "ckb")).hasSize(1);
        assertThat(match(lex, "\u0633\u064A\u0628", "ar")).isEmpty();
        assertThat(match(lex, "\u0643\u0648\u0632", "ar")).hasSize(1);
        assertThat(match(lex, "\u0643\u0648\u0632", "ckb")).isEmpty();
    }

    // ───────────────────────── thresholds ─────────────────────────

    @Test
    void thresholds_defaultsAreValidAndEachProfileIsWhatTheTableSays() {
        Thresholds d = TextMod.DEFAULT_THRESHOLDS;
        assertThat(TextMod.validateThresholds(d).ok()).isTrue();
        assertThat(d.bands("public", "strong")).isEqualTo(new Bands(0.60, 0.80, 0.92, 0.98));
        assertThat(d.bands("public", "medium")).isEqualTo(new Bands(0.70, 0.85, 0.95, null));
        assertThat(d.bands("public", "none")).isEqualTo(new Bands(null, null, null, null));
        assertThat(d.bands("identity", "strong")).isEqualTo(new Bands(null, null, 0.70, 0.90));
        assertThat(d.bands("private", "strong")).isEqualTo(new Bands(0.75, 0.95, null, null));
        assertThat(d.bands("search", "medium")).isEqualTo(new Bands(null, 0.85, null, null));
        assertThat(code(TextMod.validateThresholds(publicStrong(0.60, 0.5, 0.92, 0.98)))).isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(publicStrong(0.60, 0.80, 0.8, 0.98)))).as("equal is not increasing").isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(publicStrong(0.60, 0.80, 0.92, 1.2)))).isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(publicStrong(0.0, 0.80, 0.92, 0.98)))).isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(publicStrong(-0.1, 0.80, 0.92, 0.98)))).isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(publicStrong(Double.NaN, 0.80, 0.92, 0.98)))).isEqualTo("bands");
        assertThat(TextMod.validateThresholds(publicStrong(0.60, 0.80, 0.92, 1.0)).ok()).as("1 is allowed").isTrue();
        Map<String, Map<String, Bands>> noPrivate = new LinkedHashMap<>(copy(d).byProfile());
        noPrivate.remove("private");
        assertThat(code(TextMod.validateThresholds(new Thresholds(noPrivate)))).isEqualTo("missing");
        Thresholds noSearchNone = copy(d);
        noSearchNone.byProfile().get("search").remove("none");
        assertThat(code(TextMod.validateThresholds(noSearchNone))).isEqualTo("missing");
        assertThat(TextMod.validateThresholds(put("identity", "none", new Bands(null, null, null, 0.5))).ok()).isTrue();
        assertThat(TextMod.COVERAGE).isEqualTo(Map.of("en", "strong", "ar", "medium", "ckb", "none", "kmr", "none", "other", "none", "unknown", "none"));
        assertThat(TextMod.PROFILE_OF).isEqualTo(Map.of("username", "identity", "display_name", "identity", "tag", "identity", "bio", "public", "caption", "public", "comment", "public", "reply", "public", "chat", "private", "search", "search"));
        assertThat(TextMod.SURFACES).hasSize(9);
        assertThat(TextMod.LANGS).containsExactly("ckb", "kmr", "ar", "en", "other", "unknown");
        assertThat(TextMod.ACTIONS).containsExactly("allow", "nudge", "limit", "hold", "block", "escalate");
        assertThat(TextMod.DEFAULT_CONFIG).isEqualTo(new TextConfig(TextMod.DEFAULT_THRESHOLDS, true, 0.5));
    }

    @Test
    void thresholds_theWholeDefaultTableAndABrokenOnesAreRefused() {
        Bands no = new Bands(null, null, null, null);
        assertThat(TextMod.DEFAULT_THRESHOLDS.byProfile()).isEqualTo(Map.of(
                "identity", Map.of("strong", new Bands(null, null, 0.70, 0.90), "medium", new Bands(null, null, 0.75, null), "none", no),
                "public", Map.of("strong", new Bands(0.60, 0.80, 0.92, 0.98), "medium", new Bands(0.70, 0.85, 0.95, null), "none", no),
                "private", Map.of("strong", new Bands(0.75, 0.95, null, null), "medium", new Bands(null, 0.97, null, null), "none", no),
                "search", Map.of("strong", new Bands(null, 0.80, null, null), "medium", new Bands(null, 0.85, null, null), "none", no)));
        assertThat(code(TextMod.validateThresholds(publicStrong(Double.NaN, 0.80, 0.92, 0.98)))).as("a value that is not a number").isEqualTo("bands");
        Map<String, Map<String, Bands>> noSearch = new LinkedHashMap<>(copy(TextMod.DEFAULT_THRESHOLDS).byProfile());
        noSearch.remove("search");
        assertThat(TextMod.validateThresholds(new Thresholds(noSearch)).ok()).isFalse();
        assertThat(TextMod.validateThresholds(null).ok()).isFalse();
        Thresholds y = copy(TextMod.DEFAULT_THRESHOLDS);
        y.byProfile().get("identity").remove("medium");
        assertThat(code(TextMod.validateThresholds(y))).isEqualTo("missing");
        Thresholds z = copy(TextMod.DEFAULT_THRESHOLDS);
        z.byProfile().get("private").put("none", null);
        assertThat(code(TextMod.validateThresholds(z))).isEqualTo("missing");
        assertThat(code(TextMod.validateThresholds(put("search", "strong", new Bands(null, 0.80, null, 0.5))))).isEqualTo("bands");
        assertThat(code(TextMod.validateThresholds(put("private", "none", new Bands(null, null, 2.0, null))))).isEqualTo("bands");
    }

    // ───────────────────────── the decision ─────────────────────────

    @Test
    void aCleanTextIsAllowedWithNothingToDo() {
        assertThat(b().d()).isEqualTo(new TextDecision("allow", List.of(), false, false, false, false, "none", false, null));
    }

    @Test
    void englishScoreBandsComment_inclusiveEdges() {
        assertThat(actsByScore("comment", "en", 0.59, 0.6, 0.79, 0.8, 0.91, 0.92, 0.97, 0.98, 1)).containsExactly("allow", "nudge", "nudge", "limit", "limit", "hold", "hold", "block", "block");
        assertThat(actsByScore("comment", "en", 0, 0.3)).containsExactly("allow", "allow");
    }

    @Test
    void arabicIsWeaker_theClassifierAloneNeverBlocks() {
        assertThat(actsByScore("comment", "ar", 0.69, 0.7, 0.84, 0.85, 0.94, 0.95, 0.999, 1)).containsExactly("allow", "nudge", "nudge", "limit", "limit", "hold", "hold", "hold");
        assertThat(b().lang("ar").score(0.9).d().review()).as("a limit decided by a weaker model is looked at by a person").isTrue();
    }

    @Test
    void kurdishOtherAndUnknown_theScoreAloneDoesNothingButAsksForASecondOpinion() {
        for (String lang : List.of("ckb", "kmr", "other", "unknown")) {
            TextDecision d = b().lang(lang).score(0.99).d();
            assertThat(d.action()).as(lang).isEqualTo("allow");
            assertThat(d.needGuard()).as(lang).isTrue();
        }
        TextConfig off = new TextConfig(TextMod.DEFAULT_THRESHOLDS, false, 0.5);
        assertThat(b().lang("ckb").score(0.49).d(off).needGuard()).isFalse();
        assertThat(b().lang("ckb").score(0.5).d(off).needGuard()).isTrue();
        assertThat(b().lang("ckb").score(0.1).d(off).needGuard()).isFalse();
        assertThat(b().lang("ckb").score(null).d(off).needGuard()).isFalse();
        assertThat(b().lang("ckb").score(0.1).lex(hit("profanity")).d(off).needGuard()).isTrue();
        assertThat(b().lang("ckb").score(0.1).d().needGuard()).as("the default asks for every Kurdish public text").isTrue();
        assertThat(b().lang("ckb").score(0.1).guard(guard("safe")).d().needGuard()).as("once asked, not again").isFalse();
    }

    private static TextDecision g(String verdict, String... c) {
        return b().lang("ckb").score(0.2).guard(guard(verdict, c)).d();
    }

    private static String en(double score, String verdict, String... c) {
        return b().score(score).guard(guard(verdict, c)).act();
    }

    @Test
    void theSecondOpinionChangesWhatTheScoreAloneWouldDo() {
        assertThat(g("safe").action()).isEqualTo("allow");
        assertThat(g("controversial").action()).isEqualTo("nudge");
        assertThat(g("unsafe", "other").action()).isEqualTo("hold");
        assertThat(g("unsafe", "harassment").action()).isEqualTo("hold");
        assertThat(g("unsafe", "violence").action()).as("the second model alone never blocks").isEqualTo("hold");
        assertThat(g("unsafe", "hate").action()).isEqualTo("hold");
        assertThat(g("unsafe", "sexual").action()).isEqualTo("hold");
        assertThat(g("unsafe").action()).as("unsafe with no category is still unsafe").isEqualTo("hold");
        TextDecision sh = g("unsafe", "self_harm");
        assertThat(sh.action()).isEqualTo("allow");
        assertThat(sh.supportCard()).isTrue();
        assertThat(sh.strike()).isEqualTo("none");
        assertThat(g("unsafe", "self_harm", "violence").action()).isEqualTo("hold");
        assertThat(en(0.85, "safe")).as("limit lowered by one").isEqualTo("nudge");
        assertThat(en(0.65, "safe")).isEqualTo("allow");
        assertThat(en(0.99, "safe")).isEqualTo("hold");
        assertThat(en(0.95, "safe")).isEqualTo("limit");
        assertThat(en(0.85, "unsafe", "other")).as("limit raised by one").isEqualTo("hold");
        assertThat(en(0.65, "unsafe", "other")).isEqualTo("hold");
        assertThat(en(0.95, "unsafe", "other")).isEqualTo("block");
        assertThat(en(0.99, "unsafe", "other")).isEqualTo("block");
        assertThat(en(0.1, "unsafe", "other")).isEqualTo("hold");
        assertThat(en(0.1, "controversial")).isEqualTo("nudge");
        assertThat(en(0.85, "controversial")).isEqualTo("limit");
        assertThat(en(0.1, "safe")).isEqualTo("allow");
        assertThat(b().score(0.85).guard(guard("safe")).d().reasons()).containsExactly("guard_safe_lowered", "score");
        assertThat(b().score(0.1).guard(guard("unsafe", "other")).d().reasons()).containsExactly("guard_unsafe");
        assertThat(b().score(0.1).guard(guard("controversial")).d().reasons()).containsExactly("guard_controversial");
    }

    @Test
    void theWordList_levelByCategoryAndSeverityAndWhoItIsAimedAt() {
        assertThat(actsBySeverity("profanity", false)).containsExactly("nudge", "nudge", "limit");
        assertThat(actsBySeverity("harassment", false)).containsExactly("nudge", "limit", "hold");
        assertThat(actsBySeverity("sexual", false)).containsExactly("nudge", "limit", "hold");
        assertThat(actsBySeverity("hate", false)).containsExactly("nudge", "hold", "block");
        assertThat(actsBySeverity("threat", false)).containsExactly("hold", "block", "block");
        assertThat(actsBySeverity("profanity", true)).containsExactly("limit", "limit", "hold");
        assertThat(actsBySeverity("harassment", true)).containsExactly("limit", "hold", "block");
        assertThat(actsBySeverity("hate", true)).containsExactly("limit", "block", "block");
        assertThat(actsBySeverity("sexual", true)).as("sexual words are not about a person").containsExactly("nudge", "limit", "hold");
        assertThat(actsBySeverity("threat", true)).containsExactly("hold", "block", "block");
        assertThat(b().lex(hit("profanity", 1), hit("hate", 3)).act()).as("the worst hit decides").isEqualTo("block");
        assertThat(b().lex(hit("profanity", 1), hit("profanity", 1, "other")).act()).isEqualTo("nudge");
        assertThat(b().lex(hit("profanity", 1)).targeted().d().reasons()).containsExactly("targeted", "lexicon");
        assertThat(b().lex(hit("hate", 3)).guard(guard("safe")).act()).as("a second opinion does not lower a word-list hit").isEqualTo("block");
        assertThat(b().lex(hit("hate", 2)).score(0.99).act()).isEqualTo("block");
        assertThat(b().lex(hit("hate", 2)).score(0.1).act()).isEqualTo("hold");
    }

    @Test
    void namesUsernamesAndTagsAreStrict() {
        for (String surface : List.of("username", "display_name", "tag")) {
            assertThat(b().surface(surface).lex(hit("profanity", 1)).act()).as(surface).isEqualTo("block");
            assertThat(b().surface(surface).lex(hit("sexual", 1)).act()).isEqualTo("block");
            TextDecision d = b().surface(surface).lex(hit("profanity", 1)).d();
            assertThat(d.messageKey()).isEqualTo("mod.blockName");
            assertThat(d.strike()).as("a bad username is not a strike").isEqualTo("none");
            assertThat(d.reasons()).contains("identity_strict");
        }
        assertThat(actsByScore("username", "en", 0.69, 0.7, 0.89, 0.9)).containsExactly("allow", "hold", "hold", "block");
        assertThat(actsByScore("username", "ar", 0.74, 0.75, 1)).containsExactly("allow", "hold", "hold");
        assertThat(b().surface("username").lang("ckb").score(0.99).act()).isEqualTo("allow");
        assertThat(b().surface("username").lex(hit("self_harm")).act()).isEqualTo("allow");
    }

    @Test
    void privateChatIsGentle_atMostLimit() {
        TextDecision d = b().surface("chat").score(0.99).d();
        assertThat(d.action()).isEqualTo("limit");
        assertThat(d.reasons()).containsExactly("score");
        assertThat(d.appealable()).isTrue();
        assertThat(d.strike()).isEqualTo("none");
        TextDecision cap = b().surface("chat").lex(hit("hate", 3)).d();
        assertThat(cap.action()).isEqualTo("limit");
        assertThat(cap.reasons()).containsExactly("lexicon", "profile_cap");
        assertThat(cap.review()).isTrue();
        assertThat(actsByScore("chat", "en", 0.74, 0.75, 0.94, 0.95)).containsExactly("allow", "nudge", "nudge", "limit");
        assertThat(actsByScore("chat", "ar", 0.96, 0.97)).containsExactly("allow", "limit");
        TextDecision threat = b().surface("chat").lex(hit("threat", 2)).d();
        assertThat(threat.action()).isEqualTo("limit");
        assertThat(threat.review()).isTrue();
        assertThat(threat.strike()).isEqualTo("none");
        assertThat(b().surface("chat").lang("ckb").score(0.1).d().needGuard()).as("Kurdish chat is not sent to the second model by default").isFalse();
        assertThat(b().surface("chat").lang("ckb").score(0.6).d().needGuard()).isTrue();
        assertThat(b().surface("chat").lang("ckb").lex(hit("profanity")).d().needGuard()).isTrue();
        assertThat(b().surface("chat").lang("ckb").score(0.1).guard(guard("unsafe", "violence")).act()).isEqualTo("limit");
    }

    @Test
    void searchIsNeverBlockedAndNeverAsksForARescan() {
        TextDecision d = b().surface("search").score(0.9).d();
        assertThat(d.action()).isEqualTo("limit");
        assertThat(d.messageKey()).isNull();
        assertThat(d.needGuard()).isFalse();
        assertThat(b().surface("search").score(null).d().rescan()).isFalse();
        assertThat(b().surface("search").lex(hit("hate", 3)).act()).isEqualTo("limit");
        assertThat(b().surface("search").lang("ckb").score(0.9).d().needGuard()).isFalse();
    }

    @Test
    void childSafety_alwaysEscalateFromAnySurface() {
        for (String surface : TextMod.SURFACES) {
            TextDecision d = b().surface(surface).score(0.0).lex(hit("minor_sexual", 1)).guard(guard("safe")).d();
            assertThat(List.of(d.action(), d.review(), d.appealable(), d.strike(), d.messageKey(), d.needGuard())).as(surface).containsExactly("escalate", true, false, "now", "mod.block", false);
        }
        assertThat(b().guard(guard("unsafe", "minor_sexual")).act()).isEqualTo("escalate");
        assertThat(b().guard(guard("controversial", "minor_sexual")).act()).as("only an unsafe verdict escalates").isEqualTo("nudge");
        assertThat(b().lex(hit("minor_sexual")).d().reasons()).containsExactly("minor_safety");
    }

    @Test
    void selfHarm_aCareCardForTheAuthorNeverAPunishment() {
        TextDecision d = b().lex(hit("self_harm", 2)).d();
        assertThat(List.of(d.action(), d.supportCard(), d.strike(), d.review())).containsExactly("allow", true, "none", false);
        assertThat(d.messageKey()).isNull();
        assertThat(d.reasons()).containsExactly("self_harm");
        TextDecision both = b().lex(hit("self_harm", 3), hit("threat", 2)).d();
        assertThat(both.action()).isEqualTo("block");
        assertThat(both.supportCard()).isTrue();
        assertThat(b().surface("chat").lex(hit("self_harm")).d().supportCard()).isTrue();
        assertThat(b().surface("username").lex(hit("self_harm")).act()).isEqualTo("allow");
        assertThat(b().score(0.99).lex(hit("self_harm")).act()).as("a hateful text is still blocked").isEqualTo("block");
    }

    @Test
    void repeatOffenders_threeActiveStrikesMoveADecisionUpOneStepNeverPastBlock() {
        assertThat(b().strikes(2).score(0.65).act()).isEqualTo("nudge");
        assertThat(b().strikes(3).score(0.65).act()).isEqualTo("limit");
        assertThat(b().strikes(9).score(0.85).act()).isEqualTo("hold");
        assertThat(b().strikes(3).score(0.95).act()).isEqualTo("block");
        assertThat(b().strikes(3).score(0.99).act()).isEqualTo("block");
        assertThat(b().strikes(3).score(0.1).act()).as("nothing to raise").isEqualTo("allow");
        assertThat(b().strikes(3).surface("chat").score(0.96).act()).as("the cap still holds").isEqualTo("limit");
        assertThat(b().strikes(3).score(0.65).d().reasons()).containsExactly("score", "strikes");
    }

    @Test
    void missingOrBrokenSignalsFailOpenAndAskForALaterCheck() {
        TextDecision none = b().score(null).d();
        assertThat(List.of(none.action(), none.rescan())).containsExactly("allow", true);
        assertThat(none.reasons()).containsExactly("no_score");
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -0.1, 1.5}) {
            TextDecision d = b().score(bad).d();
            assertThat(List.of(d.action(), d.rescan())).as(String.valueOf(bad)).containsExactly("allow", true);
            assertThat(d.reasons()).containsExactly("bad_score");
        }
        assertThat(b().score(null).lex(hit("hate", 3)).act()).as("the word list still works without the model").isEqualTo("block");
        for (TextDecision d : List.of(b().surface("post").d(), b().lang("fr").d())) {
            assertThat(List.of(d.action(), d.rescan())).containsExactly("allow", true);
            assertThat(d.reasons()).containsExactly("invalid_input");
        }
        for (double strikes : new double[]{-1, 1.5, Double.NaN}) assertThat(b().score(0.99).strikes(strikes).d().reasons().get(0)).isEqualTo("invalid_input");
    }

    @Test
    void whenToAskForTheSecondOpinion_languagesTheModelKnows() {
        assertThat(b().score(0.1).d().needGuard()).isFalse();
        assertThat(b().score(0.65).d().needGuard()).isFalse();
        assertThat(b().score(0.8).d().needGuard()).isTrue();
        assertThat(b().score(0.91).d().needGuard()).isTrue();
        assertThat(b().score(0.92).d().needGuard()).isTrue();
        assertThat(b().score(0.97).d().needGuard()).isTrue();
        assertThat(b().score(0.98).d().needGuard()).isFalse();
        assertThat(b().score(0.85).guard(guard("safe")).d().needGuard()).isFalse();
        assertThat(b().score(0.1).lex(hit("hate", 2)).d().needGuard()).as("the word list and the model disagree").isTrue();
        assertThat(b().score(0.1).lex(hit("hate", 3)).d().needGuard()).as("the word list is already at the top").isFalse();
        assertThat(b().score(null).lex(hit("hate", 2)).d().needGuard()).isFalse();
        assertThat(b().score(0.1).lex(hit("profanity", 1)).d().needGuard()).isFalse();
        assertThat(b().lang("ar").score(0.86).d().needGuard()).isTrue();
        assertThat(b().lang("ar").score(0.99).d().needGuard()).as("the classifier alone cannot block Arabic, the second opinion can still raise it").isTrue();
    }

    @Test
    void whatADecisionCarriesAlong_reviewAppealStrikeMessageKey() {
        assertThat(d2(b().score(0.65))).isEqualTo(row("nudge", false, false, "none", "mod.nudge"));
        assertThat(d2(b().score(0.85))).isEqualTo(row("limit", false, true, "none", "mod.limited"));
        assertThat(d2(b().lang("ar").score(0.9))).isEqualTo(row("limit", true, true, "none", "mod.limited"));
        assertThat(d2(b().lex(hit("hate", 2)))).isEqualTo(row("hold", true, true, "after_review", "mod.hold"));
        assertThat(d2(b().score(0.99))).isEqualTo(row("block", true, true, "after_review", "mod.block"));
        assertThat(d2(b().lex(hit("hate", 3)))).isEqualTo(row("block", true, true, "now", "mod.block"));
        assertThat(d2(b().lex(hit("threat", 3)))).isEqualTo(row("block", true, true, "now", "mod.block"));
        assertThat(d2(b().lex(hit("threat", 2)))).as("only the top severity is a strike straight away").isEqualTo(row("block", true, true, "after_review", "mod.block"));
        assertThat(d2(b().lex(hit("harassment", 3)))).isEqualTo(row("hold", true, true, "after_review", "mod.hold"));
        assertThat(d2(b().lex(hit("harassment", 2)))).isEqualTo(row("limit", false, true, "none", "mod.limited"));
        assertThat(d2(b().lex(hit("harassment", 2), hit("hate", 2)))).isEqualTo(row("hold", true, true, "after_review", "mod.hold"));
        assertThat(d2(b().lex(hit("profanity", 3)).lang("ckb"))).as("a limit in a language the model does not know is looked at").isEqualTo(row("limit", true, true, "none", "mod.limited"));
        assertThat(d2(b().surface("username").lex(hit("hate", 3)))).isEqualTo(row("block", true, true, "none", "mod.blockName"));
    }

    @Test
    void theWholePath_prepareFindTheLanguageNormalizeMatchTheListDecide() {
        PreparedLexicon lex = val(TextMod.prepareLexicon(List.of(e("alpha", "harassment", 2, "en"), e("\u0633\u06CC\u0628", "harassment", 2, "ckb"))));
        java.util.function.BiFunction<String, Object[], TextDecision> run = (raw, opts) -> {
            String text = val(TextMod.prepareText(raw));
            Detected det = TextMod.detectLanguage(text);
            Skeleton norm = TextMod.normalizeForMatch(text);
            return TextMod.decideText(new TextSignals("comment", det.lang(), (Double) opts[0], TextMod.matchLexicon(norm.tokens(), lex, det.langs()), null), new TextContext((Boolean) opts[1], 0));
        };
        assertThat(run.apply("you are alpha and the rest", new Object[]{0.3, false}).action()).isEqualTo("limit");
        assertThat(run.apply("y\u200Bou are a l p h a to me", new Object[]{0.3, false}).action()).as("hidden and spaced letters do not help").isEqualTo("limit");
        assertThat(run.apply("you are alpha and the rest", new Object[]{0.3, true}).action()).isEqualTo("hold");
        assertThat(run.apply("you are kind and the best", new Object[]{0.3, false}).action()).isEqualTo("allow");
        TextDecision ck = run.apply("\u0626\u06D5\u0645\u0695\u06C6 \u0633\u064A\u0628 \u0647\u06D5\u0648\u0627 \u062E\u06C6\u0634\u06D5", new Object[]{0.99, false});
        assertThat(ck.action()).as("the Kurdish word list works; the score alone would not").isEqualTo("limit");
        assertThat(ck.needGuard()).isTrue();
        assertThat(run.apply("\u0626\u06D5\u0645\u0695\u06C6 \u0647\u06D5\u0648\u0627 \u062E\u06C6\u0634\u06D5", new Object[]{0.99, false}).action()).isEqualTo("allow");
    }

    // ───────────────────────── measuring and calibrating ─────────────────────────

    private static final List<Sample> S6 = List.of(new Sample(0.9, true), new Sample(0.8, true), new Sample(0.7, false), new Sample(0.4, true), new Sample(0.2, false), new Sample(0.1, false));

    @Test
    void evaluate_countsAndTheUsualRates() {
        Evaluation ev = TextMod.evaluate(S6, 0.7);
        assertThat(List.of(ev.tp(), ev.fp(), ev.fn(), ev.tn())).containsExactly(2, 1, 1, 2);
        assertThat(ev.precision()).isEqualTo(2.0 / 3);
        assertThat(ev.recall()).isEqualTo(2.0 / 3);
        assertThat(ev.fpr()).isEqualTo(1.0 / 3);
        assertThat(ev.f1()).isCloseTo(2.0 / 3, within(1e-12));
        Evaluation all = TextMod.evaluate(S6, 0);
        assertThat(List.of(all.tp(), all.fp(), all.fn(), all.tn())).containsExactly(3, 3, 0, 0);
        assertThat(all.fpr()).isEqualTo(1.0);
        Evaluation none = TextMod.evaluate(S6, 1);
        assertThat(List.of(none.tp(), none.fp())).containsExactly(0, 0);
        assertThat(none.precision()).isNull();
        assertThat(none.recall()).isEqualTo(0.0);
        assertThat(none.f1()).isNull();
        assertThat(none.fpr()).isEqualTo(0.0);
        assertThat(TextMod.evaluate(List.of(), 0.5)).isEqualTo(new Evaluation(0, 0, 0, 0, null, null, null, null));
        assertThat(TextMod.evaluate(List.of(new Sample(0.5, false)), 0.5).fp()).as("the threshold is inclusive").isEqualTo(1);
        assertThat(TextMod.evaluate(List.of(new Sample(0.1, false), new Sample(0.65, false), new Sample(0.2, false), new Sample(0.3, false)), 0.6).fpr()).as("the share of harmless texts flagged").isEqualTo(0.25);
        assertThat(TextMod.evaluate(List.of(new Sample(0.5, true)), 0.9).f1()).isNull();
        assertThat(TextMod.evaluate(List.of(new Sample(0.5, true)), 0.5).f1()).isEqualTo(1.0);
    }

    private static List<Sample> cal() {
        double[] scores = {0.95, 0.9, 0.85, 0.8, 0.7, 0.6, 0.5, 0.4};
        boolean[] toxic = {true, true, true, false, true, false, true, false};
        List<Sample> out = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) out.add(new Sample(scores[i], toxic[i]));
        return out;
    }

    @Test
    void calibrate_theLowestThresholdThatKeepsTheWantedPrecision() {
        List<Sample> s = cal();
        Calibration r = val(TextMod.calibrate(s, 0.8, 1));
        assertThat(r.threshold()).isEqualTo(0.7);
        assertThat(r.precision()).isEqualTo(4.0 / 5);
        assertThat(r.recall()).isEqualTo(4.0 / 5);
        assertThat(r.flagged()).isEqualTo(5);
        assertThat(val(TextMod.calibrate(s, 1, 1)).threshold()).isEqualTo(0.85);
        assertThat(val(TextMod.calibrate(s, 0.5, 1)).threshold()).isEqualTo(0.4);
        assertThat(val(TextMod.calibrate(s, 0.8, 4)).threshold()).isEqualTo(0.7);
        assertThat(code(TextMod.calibrate(s, 0.8, 5))).isEqualTo("no_threshold");
        assertThat(code(TextMod.calibrate(s, 1, 4))).isEqualTo("no_threshold");
        List<Sample> ties = List.of(new Sample(0.9, true), new Sample(0.9, false), new Sample(0.5, true), new Sample(0.5, true));
        assertThat(val(TextMod.calibrate(ties, 0.5, 1)).threshold()).isEqualTo(0.5);
        assertThat(code(TextMod.calibrate(ties, 1, 1))).isEqualTo("no_threshold");
        assertThat(code(TextMod.calibrate(List.of(), 0.9, 1))).isEqualTo("no_samples");
        assertThat(code(TextMod.calibrate(s, 0, 1))).isEqualTo("bad_target");
        assertThat(code(TextMod.calibrate(s, 1.1, 1))).isEqualTo("bad_target");
        assertThat(code(TextMod.calibrate(s, 0.9, 0))).isEqualTo("bad_target");
        assertThat(code(TextMod.calibrate(s, 0.9, 1.5))).isEqualTo("bad_target");
        assertThat(code(TextMod.calibrate(List.of(new Sample(1.2, true)), 0.9, 1))).isEqualTo("bad_score");
        assertThat(code(TextMod.calibrate(List.of(new Sample(Double.NaN, true)), 0.9, 1))).isEqualTo("bad_score");
        assertThat(val(TextMod.calibrate(List.of(new Sample(0.3, true)), 1, 1)).threshold()).isEqualTo(0.3);
        assertThat(val(TextMod.calibrate(List.of(new Sample(0.3, true)), 1, 1)).recall()).isEqualTo(1.0);
    }

    @Test
    void calibrate_agreesWithTryingEveryThresholdByHand() {
        Rng r = new Rng(5);
        double[] targets = {0.5, 0.7, 0.9, 1};
        for (int t = 0; t < 200; t++) {
            int n = 1 + (int) Math.floor(r.next() * 25);
            List<Sample> s = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                double score = Math.floor(r.next() * 10) / 10;
                s.add(new Sample(score, r.next() < 0.4));
            }
            double target = targets[(int) Math.floor(r.next() * 4)];
            int minP = 1 + (int) Math.floor(r.next() * 3);
            Double expected = null;
            Set<Double> distinct = new LinkedHashSet<>();
            for (Sample x : s) distinct.add(x.score());
            for (double th : distinct.stream().sorted().toList()) {
                Evaluation ev = TextMod.evaluate(s, th);
                if (ev.precision() != null && ev.precision() >= target && ev.tp() >= minP) {
                    expected = th;
                    break;
                }
            }
            Result<Calibration> got = TextMod.calibrate(s, target, minP);
            assertThat(got.ok() ? Double.valueOf(got.value().threshold()) : null).as(s + " " + target + " " + minP).isEqualTo(expected);
        }
    }

    // ───────────── every hidden character, every mark, every fold, one by one (so a shortened range is noticed) ─────────────

    @Test
    void prepareText_eachHiddenControlSpaceAndLineBreakIsHandledOnItsOwn() {
        List<Integer> hidden = new ArrayList<>(List.of(0x00AD));
        hidden.addAll(range(0x200B, 0x200F));
        hidden.add(0x2060);
        hidden.addAll(range(0x202A, 0x202E));
        hidden.addAll(range(0x2066, 0x2069));
        hidden.add(0xFEFF);
        for (int c : hidden) assertThat(val(TextMod.prepareText("a" + cp(c) + "b"))).as("U+" + Integer.toHexString(c)).isEqualTo("ab");
        List<Integer> controls = new ArrayList<>(range(0x00, 0x08));
        controls.addAll(List.of(0x0B, 0x0C));
        controls.addAll(range(0x0E, 0x1F));
        controls.addAll(range(0x7F, 0x9F));
        controls.remove(Integer.valueOf(0x85));
        for (int c : controls) assertThat(val(TextMod.prepareText("x" + cp(c) + "y"))).as("U+" + Integer.toHexString(c)).isEqualTo("x y");
        List<Integer> spaces = new ArrayList<>(List.of(0x09, 0x00A0, 0x1680));
        spaces.addAll(range(0x2000, 0x200A));
        spaces.addAll(List.of(0x202F, 0x205F, 0x3000));
        for (int c : spaces) assertThat(val(TextMod.prepareText("a" + cp(c).repeat(3) + "b"))).as("U+" + Integer.toHexString(c)).isEqualTo("a b");
        for (int c : List.of(0x0A, 0x0D, 0x2028, 0x2029, 0x85)) assertThat(val(TextMod.prepareText("a" + cp(c) + "b"))).as("U+" + Integer.toHexString(c)).isEqualTo("a\nb");
        assertThat(val(TextMod.prepareText("a\n\n\nb"))).isEqualTo("a\n\nb");
        assertThat(val(TextMod.prepareText("a\n\nb"))).isEqualTo("a\n\nb");
        assertThat(val(TextMod.prepareText("a\nb"))).isEqualTo("a\nb");
        assertThat(val(TextMod.prepareText("a"))).isEqualTo("a");
        assertThat(code(TextMod.prepareText("\u0000"))).isEqualTo("empty");
        for (int c : List.of(0x2010, 0x2061, 0x00A1, 0x0645)) assertThat(val(TextMod.prepareText("a" + cp(c) + "b")).length()).as("U+" + Integer.toHexString(c) + " is kept").isEqualTo(3);
    }

    @Test
    void chunkText_eachSentenceMarkIsAPlaceToCutLongTextStopsAtTenPiecesALoneSpaceIsNotAPiece() {
        for (String c : List.of("\n", " ", "\u060C", "\u061B", "\u061F", ".", "!", "?", ":", ";", ",", "\u06D4")) {
            List<String> p = TextMod.chunkText("x".repeat(700) + c + "y".repeat(700));
            assertThat(p.stream().map(x -> noSpaces(x).length()).toList()).as(c).containsExactly(c.equals(" ") || c.equals("\n") ? 700 : 701, 700);
        }
        assertThat(TextMod.chunkText("a".repeat(20000))).hasSize(10);
        assertThat(TextMod.chunkText("a".repeat(10000))).hasSize(10);
        assertThat(TextMod.chunkText("a".repeat(9000))).hasSize(9);
        assertThat(TextMod.chunkText("a".repeat(1000) + " ")).as("a piece with only a space is dropped").hasSize(1);
        assertThat(TextMod.chunkText("a".repeat(700) + " " + "b".repeat(299)).stream().map(String::length)).as("a text of exactly 1000 is one piece").containsExactly(1000);
        assertThat(TextMod.chunkText("a".repeat(700) + " " + "b".repeat(300))).hasSize(2);
    }

    @Test
    void combineChunks_aScoreBelow0OrAbove1IsAFailedPiece0And1AreFine() {
        assertThat(TextMod.combineChunks(List.of(-0.1))).isEqualTo(new Combined(null, false));
        assertThat(TextMod.combineChunks(List.of(1.5))).isEqualTo(new Combined(null, false));
        assertThat(TextMod.combineChunks(List.of(0.0))).isEqualTo(new Combined(0.0, true));
        assertThat(TextMod.combineChunks(List.of(1.0))).isEqualTo(new Combined(1.0, true));
    }

    @Test
    void normalizeForMatch_everyMarkEveryFoldedLetterEveryDigit() {
        List<Integer> marks = new ArrayList<>(range(0x0300, 0x036F));
        marks.add(0x0640);
        marks.addAll(range(0x064B, 0x065F));
        marks.add(0x0670);
        marks.addAll(range(0x06D6, 0x06ED));
        for (int c : marks) assertThat(n("a" + cp(c) + "b")).as("U+" + Integer.toHexString(c)).isEqualTo("ab");
        for (int c : List.of(0x0370, 0x0639, 0x06EE, 0x064A)) assertThat(n("a" + cp(c) + "b")).as("U+" + Integer.toHexString(c) + " is a letter").isNotEqualTo("ab");
        int[][] folds = {{0x064A, 0x06CC}, {0x0649, 0x06CC}, {0x06D0, 0x06CC}, {0x06CE, 0x06CC}, {0x0643, 0x06A9}, {0x0629, 0x0647}, {0x06D5, 0x0647}, {0x06BE, 0x0647}, {0x06C6, 0x0648}, {0x0624, 0x0648}, {0x06C7, 0x0648}, {0x0695, 0x0631}, {0x06B5, 0x0644}, {0x0671, 0x0627}};
        for (int[] f : folds) assertThat(n("\u0633" + cp(f[0]) + "\u0628")).as("U+" + Integer.toHexString(f[0])).isEqualTo(n("\u0633" + cp(f[1]) + "\u0628"));
        assertThat(n("\u0660\u0661\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669")).isEqualTo("0123456789");
        assertThat(n("\u06F0\u06F1\u06F2\u06F3\u06F4\u06F5\u06F6\u06F7\u06F8\u06F9")).isEqualTo("0123456789");
        assertThat(n("\u065F")).isEmpty();
        assertThat(n("\u0661")).isEqualTo("1");
        assertThat(n("\u06FA")).as("one past the Persian digits is a letter").isEqualTo("\u06FA");
        assertThat(n("ca5h")).isEqualTo("cash");
        assertThat(n("wai7")).isEqualTo("wait");
        assertThat(n("b0at")).isEqualTo("boat");
        assertThat(n("b1t")).isEqualTo("bit");
        assertThat(n("b4d")).isEqualTo("bad");
        assertThat(TextMod.normalizeForMatch("go@ home").tokens()).containsExactly("go", "home");
        assertThat(TextMod.normalizeForMatch("go$ home").tokens()).containsExactly("go", "home");
        assertThat(TextMod.normalizeForMatch("go @home").tokens()).containsExactly("go", "home");
        assertThat(n("a@b")).as("the @ becomes a letter a, then repeated letters collapse").isEqualTo("ab");
        assertThat(n("x$y")).isEqualTo("xsy");
        assertThat(n("b a a d")).isEqualTo("bad");
        assertThat(n("a a a")).isEqualTo("a");
        assertThat(n("b a a a c")).isEqualTo("bac");
        assertThat(TextMod.normalizeForMatch("\uD801\uDC30 \uD801\uDC31 \uD801\uDC32").tokens()).as("a letter outside the basic plane is one letter, so spaced-out letters of any script are joined").hasSize(1);
        assertThat(n("x yy z")).isEqualTo("xyz");
    }

    @Test
    void prepareLexicon_sizeLimitsShortWordsAndPrefixesCountedInLettersNotUtf16Units() {
        assertThat(TextMod.MAX_LEXICON).isEqualTo(20000);
        List<LexEntry> max = new ArrayList<>();
        for (int i = 0; i < TextMod.MAX_LEXICON; i++) max.add(e("alpha", "profanity", 1));
        assertThat(val(TextMod.prepareLexicon(max)).size()).isEqualTo(1);
        max.add(e("alpha", "profanity", 1));
        assertThat(code(TextMod.prepareLexicon(max))).isEqualTo("size");
        assertThat(code(TextMod.prepareLexicon(java.util.Arrays.asList((LexEntry) null)))).isEqualTo("entry");
        assertThat(code(TextMod.prepareLexicon(List.of(new LexEntry("alpha", null, "profanity", 1, "word"))))).isEqualTo("entry");
        assertThat(code(TextMod.prepareLexicon(List.of(new LexEntry(null, "any", "profanity", 1, "word"))))).isEqualTo("entry");
        assertThat(code(TextMod.prepareLexicon(List.of(new LexEntry("alpha", "any", "profanity", 0, "word"))))).isEqualTo("entry");
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha", "profanity", 3)))).size()).isEqualTo(1);
        assertThat(code(TextMod.prepareLexicon(List.of(new LexEntry("alpha", "any", "profanity", 1, "regex"))))).isEqualTo("entry");
        assertThat(val(TextMod.prepareLexicon(List.of(e("ab", "profanity", 1)))).size()).as("two letters are enough for a whole word").isEqualTo(1);
        assertThat(code(TextMod.prepareLexicon(List.of(e("a", "profanity", 1))))).isEqualTo("short_word");
        assertThat(code(TextMod.prepareLexicon(List.of(e("\uD801\uDC30", "profanity", 1))))).as("one letter outside the basic plane is still one letter").isEqualTo("short_word");
        assertThat(val(TextMod.prepareLexicon(List.of(e("abc", "hate", 1, "any", "prefix")))).size()).as("three letters are enough for a prefix").isEqualTo(1);
        assertThat(code(TextMod.prepareLexicon(List.of(e("ab", "hate", 1, "any", "prefix"))))).isEqualTo("short_prefix");
        assertThat(code(TextMod.prepareLexicon(List.of(e("\uD801\uDC30\uD801\uDC31", "hate", 1, "any", "prefix"))))).as("two letters outside the basic plane are two letters").isEqualTo("short_prefix");
        assertThat(code(TextMod.prepareLexicon(List.of(e("alpha beta", "profanity", 1, "any", "phrase"), e("single", "profanity", 1, "any", "phrase"))))).isEqualTo("tokens");
        assertThat(code(TextMod.prepareLexicon(List.of(e("a b c", "profanity", 1, "any", "phrase"), e("alpha", "profanity", 1, "any", "phrase"))))).isEqualTo("tokens");
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha beta", "profanity", 1, "any", "phrase")))).size()).isEqualTo(1);
        assertThat(val(TextMod.prepareLexicon(List.of(e("alpha beta gamma", "profanity", 1, "any", "phrase")))).size()).isEqualTo(1);
        assertThat(val(TextMod.prepareLexicon(List.of())).size()).isEqualTo(0);
    }

    private static List<Integer> sev(Result<PreparedLexicon> lex, String text, String... langs) {
        return match(val(lex), text, langs).stream().map(LexHit::severity).toList();
    }

    @Test
    void prepareLexicon_sameWordTwoLanguagesTwoMatchKindsAndUpgradesLandInTheRightEntry() {
        Result<PreparedLexicon> words = TextMod.prepareLexicon(List.of(e("alpha", "hate", 1, "ckb"), e("alpha", "hate", 1, "ar"), e("alpha", "hate", 3, "ar")));
        assertThat(sev(words, "alpha", "ar")).containsExactly(3);
        assertThat(sev(words, "alpha", "ckb")).containsExactly(1);
        assertThat(sev(words, "alpha", "ckb", "ar")).containsExactly(3, 1);
        Result<PreparedLexicon> phrases = TextMod.prepareLexicon(List.of(e("b c", "hate", 1, "ckb", "phrase"), e("b c", "hate", 1, "ar", "phrase"), e("b c", "hate", 3, "ar", "phrase")));
        assertThat(sev(phrases, "b c", "ar")).containsExactly(3);
        assertThat(sev(phrases, "b c", "ckb")).containsExactly(1);
        Result<PreparedLexicon> prefixes = TextMod.prepareLexicon(List.of(e("delt", "hate", 1, "any", "prefix"), e("delt", "hate", 3, "any", "prefix")));
        assertThat(sev(prefixes, "delta", "en")).containsExactly(3);
        Result<PreparedLexicon> prefixLang = TextMod.prepareLexicon(List.of(e("delt", "hate", 1, "ckb", "prefix"), e("delt", "hate", 1, "ar", "prefix"), e("delt", "hate", 3, "ar", "prefix")));
        assertThat(sev(prefixLang, "delta", "ar")).containsExactly(3);
        assertThat(sev(prefixLang, "delta", "ckb")).containsExactly(1);
        Result<PreparedLexicon> third = TextMod.prepareLexicon(List.of(e("alpha", "hate", 1), e("alpha", "hate", 3), e("alpha", "hate", 2)));
        assertThat(sev(third, "alpha", "en")).as("a lower severity after a higher one does not win").containsExactly(3);
        Result<PreparedLexicon> same = TextMod.prepareLexicon(List.of(e("alpha", "hate", 2), e("alpha", "hate", 2)));
        assertThat(sev(same, "alpha", "en")).containsExactly(2);
        Result<PreparedLexicon> kinds = TextMod.prepareLexicon(List.of(e("alpha", "hate", 1, "any", "word"), e("alpha", "hate", 3, "any", "prefix")));
        assertThat(sev(kinds, "alpha", "en")).containsExactly(3, 1);
    }

    private static List<String> mm(List<LexEntry> entries, String text, String... langs) {
        return match(val(TextMod.prepareLexicon(entries)), text, langs.length == 0 ? new String[]{"en"} : langs).stream().map(h -> h.category() + ":" + h.severity()).toList();
    }

    @Test
    void matchLexicon_prefixOfExactlyThreeLettersLanguageOfPrefixesAndPhrasesPhraseBordersSameHitsDifferInSeverityOrCategory() {
        List<LexEntry> p3 = List.of(e("abc", "hate", 1, "any", "prefix"));
        assertThat(mm(p3, "abcd")).containsExactly("hate:1");
        assertThat(mm(p3, "abc")).containsExactly("hate:1");
        assertThat(mm(p3, "ab")).isEmpty();
        assertThat(mm(List.of(e("delt", "hate", 1, "ckb", "prefix")), "delta", "en")).isEmpty();
        assertThat(mm(List.of(e("delt", "hate", 1, "ckb", "prefix")), "delta", "ckb")).containsExactly("hate:1");
        assertThat(mm(List.of(e("beta gamma", "hate", 1, "ckb", "phrase")), "beta gamma", "en")).isEmpty();
        assertThat(mm(List.of(e("beta gamma", "hate", 1, "ckb", "phrase")), "beta gamma", "ckb")).containsExactly("hate:1");
        assertThat(mm(List.of(e("beta gamma", "hate", 1, "any", "phrase")), "xbeta gamma")).isEmpty();
        assertThat(mm(List.of(e("beta gamma", "hate", 1, "any", "phrase")), "beta gammax")).isEmpty();
        assertThat(mm(List.of(e("beta gamma", "hate", 1, "any", "phrase")), "beta gamma")).containsExactly("hate:1");
        assertThat(mm(List.of(e("alpha", "hate", 1, "ckb"), e("alpha", "hate", 3, "ar")), "alpha", "ckb", "ar")).as("the same word with two severities gives two hits, worst first").containsExactly("hate:3", "hate:1");
        assertThat(mm(List.of(e("alpha", "hate", 2, "ckb"), e("alpha", "harassment", 2, "ar")), "alpha", "ckb", "ar")).as("the same word in two categories gives two hits").containsExactly("harassment:2", "hate:2");
        assertThat(mm(List.of(e("alpha", "hate", 2), e("alpha", "hate", 2, "any", "prefix")), "alpha")).as("a word and a prefix that find the same thing are one hit").containsExactly("hate:2");
    }

    @Test
    void searchAndTheOtherProfiles_bothSidesOfEveryEdge() {
        assertThat(actsByScore("search", "en", 0.79, 0.8)).containsExactly("allow", "limit");
        assertThat(actsByScore("search", "ar", 0.84, 0.85)).containsExactly("allow", "limit");
        assertThat(actsByScore("chat", "ar", 0.96, 0.97)).containsExactly("allow", "limit");
        assertThat(actsByScore("tag", "en", 0.89, 0.9)).containsExactly("hold", "block");
        assertThat(actsByScore("display_name", "ar", 0.74, 0.75)).containsExactly("allow", "hold");
        assertThat(actsByScore("bio", "ar", 0.69, 0.7)).containsExactly("allow", "nudge");
        assertThat(actsByScore("caption", "ar", 0.94, 0.95)).containsExactly("limit", "hold");
    }

    @Test
    void decisionDetails_reasonsNoExtraNoiseEdgeScoresAndWhatEachFieldSays() {
        assertThat(b().lex(hit("threat", 2)).d().reasons()).as("a block from the word list is not a cap in a public place").containsExactly("lexicon");
        assertThat(b().lex(hit("threat", 3)).d().reasons()).containsExactly("lexicon");
        assertThat(b().lex(hit("hate", 3)).d().reasons()).containsExactly("lexicon");
        assertThat(b().lex(hit("hate", 3)).targeted().d().reasons()).containsExactly("lexicon");
        assertThat(b().lex(hit("profanity", 1), hit("harassment", 1)).targeted().d().reasons()).as("said once").containsExactly("targeted", "lexicon");
        assertThat(b().lex(hit("sexual", 1)).targeted().d().reasons()).containsExactly("lexicon");
        assertThat(b().score(0.99).strikes(3).d().reasons()).containsExactly("score");
        assertThat(b().score(0.98).d().reasons()).containsExactly("score");
        assertThat(b().score(0.99).guard(guard("unsafe", "other")).d().reasons()).containsExactly("guard_unsafe", "score");
        assertThat(b().score(0.1).guard(guard("safe")).d().reasons()).isEmpty();
        assertThat(b().score(0.0).d().reasons()).isEmpty();
        assertThat(b().score(1.0).d().reasons()).containsExactly("score");
        assertThat(b().lex(hit("harassment", 2)).surface("chat").d().reasons()).containsExactly("lexicon");
        assertThat(b().surface("chat").lex(hit("threat", 3)).d().reasons()).containsExactly("lexicon", "profile_cap");
        TextDecision zero = b().score(0.0).d();
        assertThat(List.of(zero.action(), zero.rescan(), zero.needGuard())).containsExactly("allow", false, false);
        TextDecision one = b().score(1.0).d();
        assertThat(List.of(one.action(), one.rescan())).containsExactly("block", false);
        assertThat(b().score(0.5).d().rescan()).isFalse();
        TextDecision mn = b().score(null).lex(hit("minor_sexual", 1)).d();
        assertThat(mn.reasons()).containsExactly("no_score", "minor_safety");
        assertThat(List.of(mn.rescan(), mn.supportCard())).containsExactly(false, false);
        TextDecision ms = b().lex(hit("minor_sexual", 1), hit("self_harm", 1)).d();
        assertThat(List.of(ms.action(), ms.supportCard())).containsExactly("escalate", true);
        assertThat(ms.reasons()).containsExactly("self_harm", "minor_safety");
        TextDecision mg = b().guard(guard("unsafe", "minor_sexual", "self_harm")).d();
        assertThat(List.of(mg.action(), mg.supportCard())).containsExactly("escalate", true);
        assertThat(b().guard(guard("unsafe", "self_harm")).d().needGuard()).isFalse();
        assertThat(b().lex(hit("hate", 1)).score(0.85).d().review()).as("a mild word plus a score the model knows well needs no person").isFalse();
        assertThat(b().lex(hit("hate", 2)).score(0.85).d().review()).isTrue();
        assertThat(b().lang("ar").score(0.75).d().review()).as("a nudge is never reviewed").isFalse();
        assertThat(b().lang("ckb").guard(guard("controversial")).d().review()).isFalse();
        assertThat(d2(b().lex(hit("harassment", 3)).targeted())).as("only a top-severity threat or hate word is a strike straight away").isEqualTo(row("block", true, true, "after_review", "mod.block"));
    }

    @Test
    void whenToAskForTheSecondOpinion_theRemainingEdges() {
        TextConfig off = new TextConfig(TextMod.DEFAULT_THRESHOLDS, false, 0.5);
        assertThat(b().lang("ar").score(0.1).d().needGuard()).as("Arabic is a language the model knows a little: only a high score asks").isFalse();
        assertThat(b().lang("ar").score(0.1).d(off).needGuard()).isFalse();
        assertThat(b().lang("ckb").lex(hit("self_harm")).score(null).d(off).needGuard()).as("a self-harm word alone does not ask the second model").isFalse();
        assertThat(b().lang("ckb").lex(hit("profanity")).score(null).d(off).needGuard()).isTrue();
        assertThat(b().score(0.85).lex(hit("hate", 3)).d().needGuard()).as("the word list already says block").isFalse();
        assertThat(b().score(0.1).lex(hit("harassment", 2)).d().needGuard()).as("a limit from the word list alone is not a disagreement").isFalse();
        assertThat(b().score(0.1).lex(hit("harassment", 3)).d().needGuard()).isTrue();
        assertThat(b().score(0.65).lex(hit("hate", 2)).d().needGuard()).isTrue();
        assertThat(b().score(0.85).lex(hit("hate", 2)).d().needGuard()).isTrue();
        assertThat(b().lang("ckb").score(0.5).d(off).needGuard()).isTrue();
        assertThat(b().lang("ckb").score(0.4999).d(off).needGuard()).isFalse();
        TextConfig from08 = new TextConfig(TextMod.DEFAULT_THRESHOLDS, false, 0.8);
        assertThat(b().lang("ckb").score(0.7).d(from08).needGuard()).isFalse();
        assertThat(b().lang("ckb").score(0.8).d(from08).needGuard()).isTrue();
    }

    @Test
    void evaluateAndCalibrate_theRemainingEdges() {
        Evaluation none = TextMod.evaluate(List.of(new Sample(0.9, false), new Sample(0.1, true)), 0.5);
        assertThat(List.of(none.tp(), none.fp(), none.fn())).containsExactly(0, 1, 1);
        assertThat(none.precision()).isEqualTo(0.0 / 1);
        assertThat(none.recall()).isEqualTo(0.0);
        assertThat(none.f1()).isNull();
        assertThat(TextMod.evaluate(List.of(new Sample(0.5, true), new Sample(0.5, true), new Sample(0.1, false)), 0.5).fpr()).isEqualTo(0.0);
        assertThat(code(TextMod.calibrate(null, 0.9, 1))).isEqualTo("no_samples");
        assertThat(code(TextMod.calibrate(List.of(new Sample(0.5, true)), Double.NaN, 1))).isEqualTo("bad_target");
        assertThat(code(TextMod.calibrate(List.of(new Sample(0.5, true)), 0.9, Double.NaN))).isEqualTo("bad_target");
        assertThat(val(TextMod.calibrate(List.of(new Sample(1, true)), 1, 1)).threshold()).isEqualTo(1.0);
        assertThat(val(TextMod.calibrate(List.of(new Sample(0, true)), 1, 1)).threshold()).isEqualTo(0.0);
        assertThat(code(TextMod.calibrate(List.of(new Sample(1.0000001, true)), 1, 1))).isEqualTo("bad_score");
        assertThat(code(TextMod.calibrate(List.of(new Sample(-0.0000001, true)), 1, 1))).isEqualTo("bad_score");
        List<Sample> lowest = List.of(new Sample(0.9, true), new Sample(0.8, true), new Sample(0.7, true));
        assertThat(val(TextMod.calibrate(lowest, 1, 1)).threshold()).as("the lowest threshold, not the first found").isEqualTo(0.7);
        assertThat(val(TextMod.calibrate(lowest, 1, 1)).recall()).isEqualTo(1.0);
        assertThat(val(TextMod.calibrate(List.of(new Sample(0.9, true), new Sample(0.8, false), new Sample(0.6, true)), 0.5, 1))).isEqualTo(new Calibration(0.6, 2.0 / 3, 1.0, 3));
        assertThat(code(TextMod.calibrate(List.of(new Sample(0.9, false)), 0.5, 1))).isEqualTo("no_threshold");
    }
}
