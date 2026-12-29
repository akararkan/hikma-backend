package ak.dev.nibras.app.search.rank;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SpamScorerTest {

    static List<SpamScorer.TagIn> tags(String... keys) {
        List<SpamScorer.TagIn> out = new ArrayList<>();
        for (int i = 0; i < keys.length; i++) out.add(new SpamScorer.TagIn(keys[i], keys[i].replace("_", ""), i + 1));
        return out;
    }

    static SpamScorer.Input in(String caption, List<SpamScorer.TagIn> tags, int copied) {
        return new SpamScorer.Input(caption, tags, "", "", "", "", copied, 0, 0.9, true);
    }

    @Test void honestPostScoresClean() {
        SpamScorer.Result r = SpamScorer.score(in("baking fresh bread at home with flour and yeast", tags("bread", "baking"), 0));
        assertEquals(0.0, r.spam());
        assertTrue(r.reasons().isEmpty());
        assertTrue(r.quality() > 0.6);
        assertNotNull(r.dupKey());
    }

    @Test void stuffedUnrelatedTagsArePenalisedAndReported() {
        SpamScorer.Result r = SpamScorer.score(in("baking fresh bread at home", tags("bread", "fyp", "viral", "trending", "follow4follow", "giveaway", "foryou"), 0));
        assertTrue(r.spam() > 0.15, "spam=" + r.spam());
        assertTrue(r.reasons().contains("TAG_TEXT_MISMATCH"));
        assertTrue(r.unfitTagKeys().containsAll(List.of("fyp", "viral", "trending")));
        assertFalse(r.unfitTagKeys().contains("bread"));
    }

    @Test void tooManyTagsAndKeywordRepeat() {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 28; i++) many.add("tag" + i + "bread");
        SpamScorer.Result r = SpamScorer.score(in("bread bread bread bread bread bread bread", tags(many.toArray(new String[0])), 0));
        assertTrue(r.reasons().contains("TAG_STUFFING"));
        assertTrue(r.reasons().contains("KEYWORD_REPEAT"));
        assertTrue(r.spam() <= 1.0);
    }

    @Test void copiedCaptionAcrossAuthors() {
        SpamScorer.Result r = SpamScorer.score(in("win a free phone follow this page now today", tags("win"), 6));
        assertTrue(r.reasons().contains("COPIED_CAPTION"));
        assertTrue(r.spam() >= 0.3);
    }

    @Test void aTagOnlyReelIsNotPenalisedForHavingNothingToCompareWith() {
        SpamScorer.Result r = SpamScorer.score(in("", tags("olive", "gardening", "trees", "harvest"), 0));
        assertEquals(0.0, r.spam());
        assertTrue(r.unfitTagKeys().isEmpty());
    }

    @Test void dupKeyIgnoresCaseDiacriticsAndOrder() {
        assertEquals(SpamScorer.dupKey(ak.dev.nibras.app.search.text.TextNormalizer.strictTokens("Çiya û ڕێکەوت kurdistan nibras")),
                SpamScorer.dupKey(ak.dev.nibras.app.search.text.TextNormalizer.strictTokens("NIBRAS ciya kurdistan û ریکهوت")));
        assertNull(SpamScorer.dupKey(List.of("short", "one")), "too little text to fingerprint");
    }

    @Test void kurdishAndArabicTagsThatFitTheirCaptionAreNotUnfit() {
        SpamScorer.Result ar = SpamScorer.score(in("طريقة خبز الخبز الطازج في البيت", tags("الخبز", "خبز_منزلي", "مخبوزات"), 0));
        assertFalse(ar.unfitTagKeys().contains("الخبز"));
        SpamScorer.Result ckb = SpamScorer.score(in("چۆنیەتی نان کردن لە ماڵەوە بە ئارد", tags("نان", "ناندروستکردن"), 0));
        assertFalse(ckb.unfitTagKeys().contains("نان"));
    }
}
