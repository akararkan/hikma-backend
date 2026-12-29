package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.api.FeedDtos.MediaDto;
import ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Question covers on feed cards (2026-12-25): only an approved, processed cover becomes the card's picture. */
class QuestionCoverMediaTest {

    @Test
    @DisplayName("an approved cover becomes an IMAGE item with its shape and placeholders")
    void approvedCover() {
        MediaDto m = FeedPipeline.coverMedia(new VariantSet(Map.of("feed", "https://cdn.test/q/feed.webp", "thumb", "https://cdn.test/q/t.webp"),
                false, 1600, 900, null, "LEHV6nWB2yk8", false, "thumbhash", "#223344"));
        assertEquals("IMAGE", m.type());
        assertEquals("https://cdn.test/q/feed.webp", m.url());
        assertEquals(1600, m.width());
        assertEquals(900, m.height());
        assertEquals(1.7778, m.aspectRatio());
        assertEquals("FILL", m.fitMode());
        assertEquals("#223344", m.dominantColor());
    }

    @Test
    @DisplayName("a cover in review, still processing or removed gives no picture")
    void hiddenOrMissing() {
        assertNull(FeedPipeline.coverMedia(null));
        assertNull(FeedPipeline.coverMedia(new VariantSet(Map.of("feed", "https://cdn.test/q.webp"), false, 10, 10, null, null, true, null, null)));
        assertNull(FeedPipeline.coverMedia(new VariantSet(Map.of(), true, 10, 10, null, null, false, null, null)));
    }

    @Test
    @DisplayName("an unknown size keeps the picture but reports no ratio")
    void unknownSize() {
        MediaDto m = FeedPipeline.coverMedia(new VariantSet(Map.of("original", "https://cdn.test/q.jpg"), false, null, null, null, null));
        assertEquals("https://cdn.test/q.jpg", m.url());
        assertNull(m.aspectRatio());
    }
}
