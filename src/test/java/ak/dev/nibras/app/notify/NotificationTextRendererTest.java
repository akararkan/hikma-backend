package ak.dev.nibras.app.notify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class NotificationTextRendererTest {

    private static String strip(String s) { return s.replace("⁨", "").replace("⁩", ""); }
    private static String en(long count, String... names) {
        return strip(NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_LIKE, List.of(names), count, "post", "en"));
    }

    @Test void englishAggregation() {
        assertThat(en(1, "Aryan")).isEqualTo("Aryan liked your post");
        assertThat(en(2, "Aryan", "Dilan")).isEqualTo("Aryan and Dilan liked your post");
        assertThat(en(3, "Aryan", "Dilan", "Rana")).isEqualTo("Aryan, Dilan and 1 other liked your post");
        assertThat(en(7, "Aryan", "Dilan", "Rana")).isEqualTo("Aryan, Dilan and 5 others liked your post");
    }

    @Test void namesAreBidiIsolated() {
        String s = NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_LIKE, List.of("Aryan"), 1, "post", "ar");
        assertThat(s).contains("⁨Aryan⁩");
    }

    @Test void arabicHasSixPluralForms() {
        // others = count - 2
        assertThat(NotificationTextRenderer.others(1, "ar")).isEqualTo("شخص آخر");
        assertThat(NotificationTextRenderer.others(2, "ar")).isEqualTo("شخصان آخران");
        assertThat(NotificationTextRenderer.others(5, "ar")).isEqualTo("5 أشخاص آخرين");
        assertThat(NotificationTextRenderer.others(15, "ar")).isEqualTo("15 شخصًا آخر");
        assertThat(NotificationTextRenderer.others(100, "ar")).isEqualTo("100 شخص آخر");
        assertThat(PluralRules.of("ar", 0)).isEqualTo(PluralRules.Category.ZERO);
    }

    @ParameterizedTest
    @CsvSource({"0,ZERO", "1,ONE", "2,TWO", "3,FEW", "10,FEW", "11,MANY", "99,MANY", "100,OTHER", "102,OTHER", "103,FEW", "111,MANY"})
    void arabicCategories(long n, PluralRules.Category expected) {
        assertThat(PluralRules.of("ar", n)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"en", "ckb", "kmr"})
    void otherLanguagesHaveOneAndOther(String lang) {
        assertThat(PluralRules.of(lang, 1)).isEqualTo(PluralRules.Category.ONE);
        assertThat(PluralRules.of(lang, 0)).isEqualTo(PluralRules.Category.OTHER);
        assertThat(PluralRules.of(lang, 2)).isEqualTo(PluralRules.Category.OTHER);
    }

    @Test void arabicVerbAgreesWithTheNumberOfActors() {
        String one = strip(NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_COMMENT, List.of("A"), 1, "post", "ar"));
        String two = strip(NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_COMMENT, List.of("A", "B"), 2, "post", "ar"));
        String many = strip(NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_COMMENT, List.of("A", "B"), 9, "post", "ar"));
        assertThat(one).contains("علّق على منشورك");
        assertThat(two).contains("علّقا على منشورك");
        assertThat(many).contains("علّقوا على منشورك").contains("7 أشخاص آخرين");
    }

    @Test void localeTagsNormalise() {
        assertThat(PluralRules.lang("ar-IQ")).isEqualTo("ar");
        assertThat(PluralRules.lang("ckb")).isEqualTo("ckb");
        assertThat(PluralRules.lang("ku")).isEqualTo("kmr");
        assertThat(PluralRules.lang("ku-Arab")).isEqualTo("ckb");
        assertThat(PluralRules.lang("ku-Latn")).isEqualTo("kmr");
        assertThat(PluralRules.lang("kmr")).isEqualTo("kmr");
        assertThat(PluralRules.lang("en_US")).isEqualTo("en");
        assertThat(PluralRules.lang(null)).isEqualTo("en");
        assertThat(PluralRules.lang("fr")).isEqualTo("en");
    }

    @Test void everyTemplatedTypeRendersInEveryLanguageWithoutPlaceholders() {
        for (NotificationCatalogue t : NotificationCatalogue.values()) {
            if (!NotificationTextRenderer.supports(t)) continue;
            for (String lang : List.of("en", "ar", "ckb", "kmr")) {
                for (long n : new long[]{1, 2, 3, 9}) {
                    String s = NotificationTextRenderer.render(t, List.of("A", "B", "C"), n, "post", lang);
                    assertThat(s).as(t + "/" + lang + "/" + n).isNotBlank().doesNotContain("{a}").doesNotContain("{p}");
                }
            }
        }
    }

    @Test void untemplatedTypesReturnNullSoTheStoredBodyIsKept() {
        assertThat(NotificationTextRenderer.render(NotificationCatalogue.OTHER, List.of("A"), 1, "post", "en")).isNull();
    }

    @Test void noActorsFallsBackToSomeone() {
        assertThat(NotificationTextRenderer.render(NotificationCatalogue.SOCIAL_FOLLOW, List.of(), 1, null, "en"))
                .isEqualTo("Someone started following you");
    }
}
