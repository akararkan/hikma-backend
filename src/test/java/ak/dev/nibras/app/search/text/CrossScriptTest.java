package ak.dev.nibras.app.search.text;

import ak.dev.nibras.app.search.SearchProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The cross-script MECHANISM (the shipped letter table is a draft needing native review; the feature is off by default). */
class CrossScriptTest {

    static final String TABLE = "search/transliteration/ckb-arabic-latin.v0-DRAFT.tsv";

    @Test void offByDefault() {
        SearchProperties p = new SearchProperties();
        assertThat(p.getCrossScript().isEnabled()).isFalse();
        assertThat(p.getCrossScript().getTable()).contains("DRAFT");
    }

    @Test void tableLoadsAndBothDirectionsWork() {
        CrossScript.Table t = CrossScript.table(TABLE);
        assertThat(t.empty()).isFalse();
        assertThat(CrossScript.toLatin(t, "کورد", 4)).contains("kurd");
        assertThat(CrossScript.toArabic(t, "kurd")).isEqualTo("کورد");
        assertThat(CrossScript.toArabic(t, "şar")).isEqualTo("شار");
        assertThat(CrossScript.toLatin(t, "ڕۆژ", 4)).containsExactly("rroj");      // multi-letter mappings win
    }

    @Test void ambiguousLettersBranchButAreBounded() {
        CrossScript.Table t = CrossScript.table(TABLE);
        List<String> v = CrossScript.toLatin(t, "وانە", 4);    // و → u|w
        assertThat(v).containsExactlyInAnyOrder("uane", "wane");
        assertThat(CrossScript.toLatin(t, "ووووووو", 2)).hasSizeLessThanOrEqualTo(2);
    }

    @Test void expandReturnsOnlyOtherScriptFormsNormalized() {
        CrossScript.Table t = CrossScript.table(TABLE);
        List<String> x = CrossScript.expand(t, List.of("kurd", "a"), 4);
        assertThat(x).containsExactly(TextNormalizer.strict("کورد"));     // one-letter token ignored, input itself never echoed
        assertThat(CrossScript.expand(t, List.of(TextNormalizer.strict("کورد")), 4)).contains("kurd");
    }

    @Test void aMissingTableDoesNothing() {
        CrossScript.Table t = CrossScript.load("search/transliteration/does-not-exist.tsv");
        assertThat(t.empty()).isTrue();
        assertThat(CrossScript.expand(t, List.of("kurd"), 4)).isEmpty();
    }
}
