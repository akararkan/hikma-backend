package ak.dev.nibras.app.activity.v2;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** "Same term" detection (brief edge case 36). The key compares; the stored term is never changed. */
class ActivitySearchTermsTest {

    @Test void trimsCollapsesSpacesAndLowerCases() {
        assertEquals("olive oil", SearchTerms.key("  Olive \t  OIL \u00A0"));
        assertTrue(SearchTerms.same("OLIVE oil", "olive   oil"));
        assertTrue(SearchTerms.same("#Gaza", "#gaza"));
    }

    @Test void nfcMakesComposedAndDecomposedEqual() {
        assertTrue(SearchTerms.same("caf\u00E9", "cafe\u0301"));
    }

    @Test void arabicYehAndKafCountAsKurdish() {
        // Arabic yeh U+064A and kaf U+0643 versus Kurdish/Farsi yeh U+06CC and keheh U+06A9.
        assertTrue(SearchTerms.same("\u0643\u062A\u064A\u0628", "\u06A9\u062A\u06CC\u0628"));
    }

    @Test void zeroWidthNonJoinerIsKeptNotStripped() {
        String withZwnj = "\u0645\u06CC\u200C\u06A9\u06D5\u0645";
        assertTrue(SearchTerms.key(withZwnj).contains("\u200C"), "ZWNJ stays in the key");
        assertFalse(SearchTerms.same(withZwnj, withZwnj.replace("\u200C", "")), "ZWNJ is meaningful in Sorani");
        assertEquals("\u0645\u06CC\u200C\u06A9\u06D5\u0645", withZwnj, "the stored term is untouched");
    }

    @Test void blankAndNullAreEmpty() {
        assertEquals("", SearchTerms.key(null));
        assertEquals("", SearchTerms.key("   "));
    }
}
