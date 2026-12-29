package ak.dev.nibras.app.post.cassandra.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The legacy hashtag index (posts_by_hashtag, tag counters, GET /tags/trending) uses the tag engine's grammar. */
class HashtagKeysTest {

    private static List<String> keys(String text) { return List.copyOf(CassandraHashtagService.extractHashtags(text)); }

    @Test
    @DisplayName("#Türkiye is one tag, not `t` (the old ASCII \\w stopped at the ü)")
    void latinWithDiacritics() {
        assertEquals(List.of("türkiye", "news"), keys("Source: A News · https://example.org/x\n\n#Türkiye #News"));
    }

    @Test
    @DisplayName("Arabic, Sorani and Kurmanji tags are indexed (the old grammar dropped them)")
    void otherScripts() {
        assertEquals(List.of("نبراس", "çiya"), keys("#نبراس #çiya"));
        assertEquals(List.of("ڕێکەوت"), keys("لە #ڕێکەوت"));
    }

    @Test
    @DisplayName("no tags, no text: empty")
    void empty() {
        assertEquals(List.of(), keys(null));
        assertEquals(List.of(), keys("no tags here, an e-mail a#b and a url https://x.org/#frag"));
    }
}
