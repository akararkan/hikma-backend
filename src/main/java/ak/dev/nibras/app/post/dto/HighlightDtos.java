package ak.dev.nibras.app.post.dto;

import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryInHighlightEntity;

import java.time.Instant;
import java.util.UUID;

/**
 * Highlights as the API returns them. The field names are those of the Cassandra rows the endpoints used to return raw,
 * so existing clients keep working; the point of the DTOs is that no storage entity is ever serialised again.
 */
public final class HighlightDtos {

    private HighlightDtos() {}

    public record Highlight(UUID authorId, Integer displayOrder, UUID highlightId, String title, String coverUrl, Instant createdAt) {
        public static Highlight of(HighlightByAuthorEntity h) {
            return h == null ? null : new Highlight(h.getAuthorId(), h.getDisplayOrder(), h.getHighlightId(),
                    h.getTitle(), h.getCoverUrl(), h.getCreatedAt());
        }
    }

    public record HighlightStory(UUID highlightId, Instant createdAt, UUID storyId, UUID authorId, String storyType,
                                 String mediaUrl, String thumbnailUrl, String textContent) {
        public static HighlightStory of(StoryInHighlightEntity s) {
            return s == null ? null : new HighlightStory(s.getHighlightId(), s.getCreatedAt(), s.getStoryId(), s.getAuthorId(),
                    s.getStoryType(), s.getMediaUrl(), s.getThumbnailUrl(), s.getTextContent());
        }
    }
}
