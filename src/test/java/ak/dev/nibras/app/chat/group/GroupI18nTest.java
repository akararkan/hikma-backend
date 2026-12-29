package ak.dev.nibras.app.chat.group;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class GroupI18nTest {

    @Test
    void everyKeyExistsInAllFourLanguages() {
        GroupI18n.all().forEach((key, row) -> {
            for (String lang : GroupI18n.LANGUAGES) {
                assertThat(row.get(lang)).as(key + " / " + lang).isNotBlank();
            }
            // each template names its actor, so the sentence is never subject-less
            if (!key.contains("member_added.two")) assertThat(row.get("en")).as(key).contains("{actor}");
        });
    }

    @Test
    void placeholdersMatchAcrossLanguages() {
        Pattern ph = Pattern.compile("\\{(\\w+)}");
        GroupI18n.all().forEach((key, row) -> {
            var en = ph.matcher(row.get("en")).results().map(r -> r.group(1)).sorted().toList();
            for (String lang : GroupI18n.LANGUAGES) {
                var other = ph.matcher(row.get(lang)).results().map(r -> r.group(1)).sorted().toList();
                // plural .two/.few variants may drop {n}; everything else must keep the same slots
                if (key.endsWith(".two")) continue;
                assertThat(other).as(key + " / " + lang).isEqualTo(en);
            }
        });
    }

    @Test
    void arabicHasSixPluralCategories() {
        assertThat(GroupI18n.pluralCategory("ar", 0)).isEqualTo("zero");
        assertThat(GroupI18n.pluralCategory("ar", 1)).isEqualTo("one");
        assertThat(GroupI18n.pluralCategory("ar", 2)).isEqualTo("two");
        assertThat(GroupI18n.pluralCategory("ar", 3)).isEqualTo("few");
        assertThat(GroupI18n.pluralCategory("ar", 10)).isEqualTo("few");
        assertThat(GroupI18n.pluralCategory("ar", 11)).isEqualTo("many");
        assertThat(GroupI18n.pluralCategory("ar", 99)).isEqualTo("many");
        assertThat(GroupI18n.pluralCategory("ar", 100)).isEqualTo("other");
        assertThat(GroupI18n.pluralCategory("ar", 103)).isEqualTo("few");     // 103 → few again (mod 100)
        assertThat(GroupI18n.pluralCategory("en", 1)).isEqualTo("one");
        assertThat(GroupI18n.pluralCategory("en", 2)).isEqualTo("other");
        assertThat(GroupI18n.pluralCategory("ckb", 1)).isEqualTo("one");
        assertThat(GroupI18n.pluralCategory("kmr", 5)).isEqualTo("other");
    }

    @Test
    void pluralSelectionPicksTheRightSentence() {
        Map<String, Object> one = Map.of("actor", "@aram", "target", "@sara", "n", 1);
        Map<String, Object> two = Map.of("actor", "@aram", "n", 2);
        Map<String, Object> five = Map.of("actor", "@aram", "n", 5);
        assertThat(GroupI18n.render("en", "chat.group.member_added", one)).contains("added").contains("@sara");
        assertThat(GroupI18n.render("en", "chat.group.member_added", five)).contains("5 members");
        assertThat(GroupI18n.render("ar", "chat.group.member_added", two)).contains("عضوين");
        assertThat(GroupI18n.render("ar", "chat.group.member_added", five)).contains("5 أعضاء");
        assertThat(GroupI18n.render("ar", "chat.group.member_added", Map.of("actor", "@a", "n", 12))).contains("12 عضوًا");
    }

    @Test
    void namesAreIsolatedSoMixedScriptsKeepTheirOrder() {
        String ar = GroupI18n.render("ar", "chat.group.member_removed", Map.of("actor", "@aram", "target", "سارا"));
        assertThat(ar).contains(GroupI18n.FSI + "@aram" + GroupI18n.PDI).contains(GroupI18n.FSI + "سارا" + GroupI18n.PDI);
        String title = GroupI18n.render("en", "chat.group.title_changed", Map.of("actor", "@a", "title", "كتاب & Book"));
        assertThat(title).contains(GroupI18n.FSI + "كتاب & Book" + GroupI18n.PDI);
        // numbers are not names: never isolated
        assertThat(GroupI18n.render("en", "chat.group.member_added", Map.of("actor", "@a", "n", 7))).contains(" 7 ");
    }

    @Test
    void unknownLanguageFallsBackToEnglishAndUnknownKeyToItself() {
        assertThat(GroupI18n.render("xx", "chat.group.created", Map.of("actor", "@a"))).contains("created the group");
        assertThat(GroupI18n.render("en", "chat.group.nope", Map.of())).isEqualTo("chat.group.nope");
        assertThat(GroupI18n.render(null, "chat.group.created", Map.of("actor", "@a"))).contains("created the group");
    }

    @Test
    void paramsJsonCarriesKeyAndParams() {
        String json = GroupI18n.paramsJson("chat.group.member_added", Map.of("actor", "@a", "n", 3));
        assertThat(json).contains("\"k\":\"chat.group.member_added\"").contains("\"n\":3").contains("\"actor\":\"@a\"");
    }

    @Test
    void nonEnglishCatalogsAreFlaggedForNativeReview() {
        assertThat(GroupI18n.catalog("en").get("needsNativeReview")).isEqualTo(false);
        for (String lang : new String[]{"ar", "ckb", "kmr"}) {
            assertThat(GroupI18n.catalog(lang).get("needsNativeReview")).as(lang).isEqualTo(true);
        }
        assertThat(GroupI18n.catalog("zz").get("language")).isEqualTo("en");
        @SuppressWarnings("unchecked") Map<String, String> strings = (Map<String, String>) GroupI18n.catalog("ckb").get("strings");
        assertThat(strings).containsKey("chat.group.created");
    }
}
