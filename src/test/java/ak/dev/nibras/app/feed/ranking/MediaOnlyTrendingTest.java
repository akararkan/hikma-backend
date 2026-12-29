package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.post.dto.FeedItemResponse;
import ak.dev.nibras.app.post.dto.PostMediaDto;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Explore's grid asks Trending for media only (GET /feed/trending?media=true): which posts count as having media. */
class MediaOnlyTrendingTest {

    private static FeedItemResponse row(String entityType, String postType, String mediaUrl, String videoUrl) {
        return new FeedItemResponse(UUID.randomUUID(), UUID.randomUUID(), null, entityType, postType,
                "preview", mediaUrl, videoUrl, 0, 0, 0, 0, 0, false, false, Instant.now());
    }

    private static PostMediaDto media(String type) {
        return new PostMediaDto("/m/1.jpg", type, null, null, null, null, 1080, 1350, null,
                null, null, null, null, null, null, null, null, null);
    }

    private static FeedItemResponse withMedia(String postType, List<PostMediaDto> items) {
        FeedItemResponse r = row("POST", postType, null, null);
        return new FeedItemResponse(r.id(), r.authorId(), null, "POST", postType, "preview", null, null,
                0, 0, 0, 0, 0, false, false, r.createdAt(), null, null, null, null, items, null, null, null);
    }

    @Test
    @DisplayName("photo posts and reels have media; text, voice, research and Q&A rows do not")
    void legacyRows() {
        assertTrue(FeedPipeline.hasVisualMedia(row("POST", "EMBEDDED", "/m/a.jpg", null)));
        assertTrue(FeedPipeline.hasVisualMedia(row("POST", "REEL", null, "/m/a.mp4")));
        assertFalse(FeedPipeline.hasVisualMedia(row("POST", "TEXT", null, null)));
        assertFalse(FeedPipeline.hasVisualMedia(row("POST", "VOICE_POST", "/m/a.m4a", null)));
        assertFalse(FeedPipeline.hasVisualMedia(row("POST", "EMBEDDED", null, null)));
        assertFalse(FeedPipeline.hasVisualMedia(row("RESEARCH", "EMBEDDED", "/m/a.jpg", null)));
        assertFalse(FeedPipeline.hasVisualMedia(null));
    }

    @Test
    @DisplayName("a media list decides by its items: an image or a video counts, audio alone does not")
    void mediaList() {
        assertTrue(FeedPipeline.hasVisualMedia(withMedia("EMBEDDED", List.of(media("IMAGE")))));
        assertTrue(FeedPipeline.hasVisualMedia(withMedia("REEL", List.of(media("VIDEO")))));
        assertFalse(FeedPipeline.hasVisualMedia(withMedia("VOICE_POST", List.of(media("AUDIO")))));
    }

    @Test
    @DisplayName("the eight-argument request (every other surface) is never media-only")
    void defaultRequestIsNotMediaOnly() {
        FeedPipeline.Request r = new FeedPipeline.Request(UUID.randomUUID(), FeedPipeline.Surface.TRENDING,
                null, 24, null, false, "global", null);
        assertFalse(r.mediaOnly());
        assertEquals(FeedPipeline.Surface.TRENDING, r.surface());
    }
}
