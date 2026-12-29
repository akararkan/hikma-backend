package ak.dev.nibras.app.search.text;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LanguageAndQueryTest {

    private static String lang(String s) { return LanguageIdentifier.detect(s).language(); }

    @Test void detectsTheFourLanguages() {
        assertEquals("en", lang("How to learn the history of the city and its people"));
        assertEquals("ar", lang("كيف أتعلم تاريخ المدينة وأهلها في هذا الكتاب"));
        assertEquals("ckb", lang("چۆن مێژووی شارەکە فێر ببم و ئەو کتێبە بخوێنمەوە"));
        assertEquals("kmr", lang("Ez dixwazim dîroka bajêr û mirovên wê ji vê pirtûkê fêr bibim"));
    }

    @Test void soraniLettersOutweighArabicWords() {
        assertEquals("ckb", lang("کوردستان ڕێکەوت"));
        assertEquals("ar", lang("القاهرة والإسكندرية"));
    }

    @Test void hawarLettersAreAStrongKurmanjiHint() {
        assertEquals("kmr", lang("çiya şêr rûmet"));
    }

    @Test void veryShortTextHasLowConfidence() {
        LanguageIdentifier.Detection d = LanguageIdentifier.detect("hi");
        assertTrue(d.confidence() < 0.7, "got " + d.confidence());
        assertEquals("und", LanguageIdentifier.detect("12345 !!!").language());
        assertEquals("und", LanguageIdentifier.detect(null).language());
    }

    @Test void queryOperators() {
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze("#Ramadan \"iftar time\" -ads @sara");
        assertEquals(java.util.List.of("ramadan"), a.tagOperands());
        assertEquals(java.util.List.of("iftar time"), a.phrases());
        assertEquals(java.util.List.of("ads"), a.excludes());
        assertEquals(java.util.List.of("sara"), a.mentionOperands());
    }

    @Test void intents() {
        assertEquals(QueryAnalyzer.Intent.TAG, QueryAnalyzer.analyze("#القرآن").intent());
        assertEquals(QueryAnalyzer.Intent.PERSON, QueryAnalyzer.analyze("@sara").intent());
        assertEquals(QueryAnalyzer.Intent.TOPIC, QueryAnalyzer.analyze("history of mosul").intent());
        assertEquals(QueryAnalyzer.Intent.QUESTION, QueryAnalyzer.analyze("how to bake bread").intent());
        assertEquals(QueryAnalyzer.Intent.QUESTION, QueryAnalyzer.analyze("كيف أصنع الخبز").intent());
        assertEquals(QueryAnalyzer.Intent.QUESTION, QueryAnalyzer.analyze("چۆن نان دروست بکەم").intent());
        assertEquals(QueryAnalyzer.Intent.QUESTION, QueryAnalyzer.analyze("çawa nan çêbikim").intent());
    }

    @Test void questionWordsAndStopWordsAreStrippedForRetrieval() {
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze("how to bake the bread");
        assertEquals(java.util.List.of("bake", "bread"), a.strictTokens());
        assertFalse(a.strictTokens().contains("how"));
        assertFalse(a.strictTokens().contains("the"));
        assertTrue(a.allStrictTokens().contains("how"));
        // a lone stop word is kept: it may be the query
        assertEquals(java.util.List.of("the"), QueryAnalyzer.analyze("the").strictTokens());
    }

    @Test void looseTokensFoldKurdishAndArabicKeyboardVariants() {
        assertEquals(java.util.List.of("ciya"), QueryAnalyzer.analyze("Çiya").looseTokens());
        assertEquals(java.util.List.of("ریکهوت"), QueryAnalyzer.analyze("ڕێکەوت").looseTokens());
    }

    @Test void timeSensitivity() {
        assertTrue(QueryAnalyzer.analyze("breaking news").timeSensitive());
        assertTrue(QueryAnalyzer.analyze("اخبار اليوم").timeSensitive());
        assertTrue(QueryAnalyzer.analyze("nûçeyên îro").timeSensitive());
        assertFalse(QueryAnalyzer.analyze("history of rome").timeSensitive());
    }

    @Test void lengthCapControlCharsAndEmpty() {
        assertTrue(QueryAnalyzer.analyze("x".repeat(500)).raw().length() <= QueryAnalyzer.MAX_QUERY_LENGTH);
        assertEquals("a b", QueryAnalyzer.analyze("a\u0000\tb").strict());
        assertTrue(QueryAnalyzer.analyze("   ").empty());
        assertTrue(QueryAnalyzer.analyze(null).empty());
    }

    @Test void injectionCharactersNeverReachTokens() {
        QueryAnalyzer.Analysis a = QueryAnalyzer.analyze("'; DROP TABLE tags; -- & | ! ( ) <-> :*");
        for (String t : a.strictTokens()) assertTrue(t.matches("[\\p{L}\\p{N}]+"), "token " + t);
    }
}
