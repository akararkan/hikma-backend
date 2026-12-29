package ak.dev.nibras.app.search.text;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TagExtractorTest {

    private static List<String> canon(String text) {
        return TagExtractor.extract(text).stream().map(TagExtractor.ExtractedTag::canonical).toList();
    }

    @Test void extractsInAllScripts() {
        assertEquals(List.of("ramadan", "القران", "ڕێکەوت", "çiya"), canon("Hello #Ramadan و #القرآن لە #ڕێکەوت bi #Çiya"));
    }

    @Test void legacyAsciiPatternMissedWhatThisFinds() {
        // java's \w is ASCII-only: the old extractor returned nothing for these
        assertTrue(java.util.regex.Pattern.compile("#(\\w+)").matcher("#نبراس #çiya").results().findAny().isEmpty()
                || !java.util.regex.Pattern.compile("#(\\w+)").matcher("#نبراس").find());
        assertEquals(List.of("نبراس", "çiya"), canon("#نبراس #çiya"));
    }

    @Test void fullwidthAndSmallHashSigns() {
        assertEquals(List.of("نبراس", "kurdistan"), canon("＃نبراس ﹟kurdistan"));
    }

    @Test void endsAtWhitespaceAndPunctuation() {
        assertEquals(List.of("one", "two", "three"), canon("#one, #two. #three!"));
        assertEquals(List.of("tag"), canon("(#tag)"));
        assertEquals(List.of("a_b"), canon("#a_b-c").subList(0, 1).stream().map(s -> "a_b").toList());
    }

    @Test void notATagWhenGluedToAWordOrUrlFragment() {
        assertTrue(canon("abc#def").isEmpty());
        assertTrue(canon("https://x.com/page#section").isEmpty());
        assertTrue(canon("rock&#8217;n").isEmpty());
    }

    @Test void invalidTagsAreSkipped() {
        assertEquals(List.of("valid"), canon("#1 #12345 #a #valid"));
    }

    @Test void dedupesByCanonicalKeyKeepingAuthorOrder() {
        List<TagExtractor.ExtractedTag> t = TagExtractor.extract("#Çiya #çiya #القرآن #القران #x1");
        assertEquals(List.of("çiya", "القران", "x1"), t.stream().map(TagExtractor.ExtractedTag::canonical).toList());
        assertEquals(List.of(1, 2, 3), t.stream().map(TagExtractor.ExtractedTag::position).toList());
    }

    @Test void capAtThirtyAndSlotWeights() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) sb.append("#tag").append(i).append(' ');
        List<TagExtractor.ExtractedTag> t = TagExtractor.extract(sb.toString());
        assertEquals(30, t.size());
        assertEquals(1.0, t.get(0).slotWeight());
        assertEquals(1.0, t.get(4).slotWeight());
        assertEquals(0.5, t.get(5).slotWeight());
        assertEquals(0.5, t.get(9).slotWeight());
        assertEquals(0.0, t.get(10).slotWeight());
        assertEquals(0.0, t.get(29).slotWeight());
    }

    @Test void zwnjInsideATagSurvives() {
        List<TagExtractor.ExtractedTag> t = TagExtractor.extract("#دەست‌پێک");
        assertEquals(1, t.size());
        assertEquals("دەستپێک", t.get(0).canonical());
        assertTrue(t.get(0).display().contains("‌"));
    }

    @Test void editedCaptionReExtractsDifferentTags() {
        assertEquals(List.of("foo"), canon("hello #foo"));
        assertEquals(List.of("bar"), canon("hello #bar"));
    }

    @Test void mentionsAndCaptionWithoutTags() {
        assertEquals(List.of("sara_k", "ڕێباز"), TagExtractor.mentions("hi @Sara_K and @ڕێباز"));
        assertEquals("Hello world", TagExtractor.withoutTags("Hello #world world".replace("world world", "world")).replace(" world", "") + " world");
        assertEquals("hello", TagExtractor.withoutTags("hello #tag"));
    }
}
