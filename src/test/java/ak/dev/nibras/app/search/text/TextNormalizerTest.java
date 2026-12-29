package ak.dev.nibras.app.search.text;

import org.junit.jupiter.api.Test;

import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/** Table-driven normalization tests in all four languages (spec §4.2, §15.3). */
class TextNormalizerTest {

    private static void strict(String in, String expected) { assertEquals(expected, TextNormalizer.strict(in), "strict(" + in + ")"); }
    private static void loose(String in, String expected) { assertEquals(expected, TextNormalizer.loose(in), "loose(" + in + ")"); }

    @Test void arabicDiacriticsTatweelAndAlefVariants() {
        strict("الْقُرْآن", "القران");              // harakat removed, alef-madda → alef
        strict("إسلام", "اسلام");
        strict("أحمد", "احمد");
        strict("ٱلله", "الله");
        strict("مـــحمد", "محمد");                  // tatweel
        strict("كتاب", "کتاب");                     // Arabic kaf → Persian / Kurdish kaf
        strict("علي", "علی");                       // Arabic yeh
        strict("مصطفى", "مصطفی");                   // alef maqsura → yeh
    }

    @Test void arabicTehMarbutaStaysStrictFoldsLoose() {
        strict("مدرسة", "مدرسة");
        loose("مدرسة", "مدرسه");
    }

    @Test void arabicKeyboardTypingOfSoraniMatchesOnTheLooseKey() {
        // "ڕێکەوت" typed on an Arabic keyboard (no ڕ ێ ە) is "ريكهوت"
        assertEquals(TextNormalizer.loose("ڕێکەوت"), TextNormalizer.loose("ريكهوت"));
        assertNotEquals(TextNormalizer.strict("ڕێکەوت"), TextNormalizer.strict("ريكهوت"));
        assertEquals(TextNormalizer.loose("کوردستان"), TextNormalizer.loose("كوردستان"));
        assertEquals(TextNormalizer.loose("ڵ"), "ل");
    }

    @Test void soraniLettersAreDistinctInStrictKeys() {
        for (String s : new String[]{"ڕ", "ڵ", "ێ", "ۆ", "ە", "ڤ"}) {
            assertEquals(s, TextNormalizer.strict(s), "strict keeps " + s);
            assertNotEquals(s, TextNormalizer.loose(s), "loose folds " + s);
        }
        strict("نەخۆشی", "نەخۆشی");
        loose("نەخۆشی", "نهخوشی");
    }

    @Test void kurmanjiHawarLettersStrictVersusLoose() {
        strict("Çîya", "çîya");
        loose("Çîya", "ciya");
        strict("ŞÊR", "şêr");
        loose("ŞÊR", "ser");
        strict("Rûmet û Xwendin", "rûmet û xwendin");
        loose("Rûmet û Xwendin", "rumet u xwendin");
        assertEquals(TextNormalizer.loose("çiya"), TextNormalizer.loose("ciya"));
    }

    @Test void turkishLocaleDoesNotChangeResults() {
        Locale saved = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            strict("KIRMIZI TITLE", "kirmizi title");
            assertEquals("title", TextNormalizer.strict("TITLE"));          // not "tıtle"
            assertEquals("i", TextNormalizer.strict("I"));
            assertEquals("istanbul", TextNormalizer.loose("İstanbul"));     // dotted capital I
            assertEquals("diyarbakir", TextNormalizer.loose("DIYARBAKIR"));
        } finally { Locale.setDefault(saved); }
    }

    @Test void digitsAreMappedToAscii() {
        strict("٢٠٢٦", "2026");                     // Arabic-Indic
        strict("۱۴۰۵", "1405");                     // Persian
        strict("Ramadan ١٤٤٧", "ramadan 1447");
    }

    @Test void zwnjAndBidiControlsAreRemovedFromKeys() {
        strict("دەست‌پێک", "دەستپێک");
        assertEquals(TextNormalizer.strict("دەست‌پێک"), TextNormalizer.strict("دەستپێک"));
        strict("‮abc‬", "abc");
        strict("a⁦b⁩", "ab");
        strict("a​b", "ab");
    }

    @Test void punctuationEmojiAndSeparators() {
        strict("hello, world!!", "hello world");
        strict("سلام 🌹 دنیا", "سلام دنیا");
        strict("don't stop", "dont stop");
        strict("my_tag-name", "my tag name");
    }

    @Test void mixedScriptTextNormalizesEachRun() {
        strict("Nibras نبراس ڕێکەوت Çiya 2026", "nibras نبراس ڕێکەوت çiya 2026");
        loose("Nibras نبراس ڕێکەوت Çiya 2026", "nibras نبراس ریکهوت ciya 2026");
    }

    @Test void tagKeysBasic() {
        TextNormalizer.TagKeys k = TextNormalizer.tagKeys("#Nibras2026");
        assertEquals("nibras2026", k.canonical());
        assertEquals("nibras2026", k.loose());
        TextNormalizer.TagKeys ar = TextNormalizer.tagKeys("#القرآن_الكريم");
        assertEquals("القران_الکریم", ar.canonical());
        assertEquals("القرانالکریم", ar.loose());
        assertEquals("ڕێکەوت", TextNormalizer.tagKeys("ڕێکەوت").canonical());
        assertEquals("ریکهوت", TextNormalizer.tagKeys("ڕێکەوت").loose());
    }

    @Test void tagZwnjKeptInDisplayOnly() {
        TextNormalizer.TagKeys with = TextNormalizer.tagKeys("دەست‌پێک");
        TextNormalizer.TagKeys without = TextNormalizer.tagKeys("دەستپێک");
        assertEquals(with.canonical(), without.canonical());
        assertEquals(with.loose(), without.loose());
        assertTrue(with.display().contains("‌"));
        assertFalse(with.canonical().contains("‌"));
    }

    @Test void tagJoinedFormIsTheAliasCandidate() {
        TextNormalizer.TagKeys k = TextNormalizer.tagKeys("my_tag");
        assertEquals("my_tag", k.canonical());
        assertEquals("mytag", k.loose());
        assertEquals("mytag", TextNormalizer.joined(k.canonical()));
        assertEquals("my_tag", TextNormalizer.tagKeys("my-tag").canonical());
        assertEquals("my_tag", TextNormalizer.tagKeys("__my__tag__").canonical());
    }

    @Test void invalidTagsAreRejected() {
        assertNull(TextNormalizer.tagKeys(null));
        assertNull(TextNormalizer.tagKeys(""));
        assertNull(TextNormalizer.tagKeys("#"));
        assertNull(TextNormalizer.tagKeys("a"));                         // too short
        assertNull(TextNormalizer.tagKeys("12345"));                     // digits only
        assertNull(TextNormalizer.tagKeys("٢٠٢٦"));                      // Arabic-Indic digits only
        assertNull(TextNormalizer.tagKeys("🔥🔥"));                       // symbols only
        assertNull(TextNormalizer.tagKeys("x".repeat(65)));              // too long
        assertNotNull(TextNormalizer.tagKeys("x".repeat(64)));
        assertNotNull(TextNormalizer.tagKeys("ab"));
    }

    @Test void kurmanjiAndSoraniTagKeys() {
        assertEquals("çiya", TextNormalizer.tagKeys("#Çiya").canonical());
        assertEquals("ciya", TextNormalizer.tagKeys("#Çiya").loose());
        assertEquals("kurdistan", TextNormalizer.tagKeys("Kurdistan").canonical());
    }

    @Test void tokensAreSplitOnSingleSpaces() {
        assertEquals(java.util.List.of("القران", "الکریم"), TextNormalizer.strictTokens("القرآن   الكريم"));
        assertTrue(TextNormalizer.strictTokens("   ").isEmpty());
        assertTrue(TextNormalizer.strictTokens(null).isEmpty());
    }

    @Test void idempotent() {
        for (String s : new String[]{"الْقُرْآن", "ڕێکەوت", "Çîya", "٢٠٢٦", "my_tag"}) {
            assertEquals(TextNormalizer.strict(s), TextNormalizer.strict(TextNormalizer.strict(s)), s);
            assertEquals(TextNormalizer.loose(s), TextNormalizer.loose(TextNormalizer.loose(s)), s);
        }
    }
}
