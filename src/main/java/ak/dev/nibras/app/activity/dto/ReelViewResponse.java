package ak.dev.nibras.app.activity.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.UUID;

@Data
@Builder
public class ReelViewResponse {

    private UUID id;
    private Integer watchedSeconds;

    private ReelSummary reel;

    /** False when the reel is gone or the viewer may no longer see it; {@code reel} then carries only its id. */
    private Boolean available;

    private LocalDateTime watchedAt;
    private String timeAgo;
    private String formattedDate;

    /** One cursor page of the watch history. {@code nextCursor} is opaque; null on the last page. */
    public record CursorPage(java.util.List<ReelViewResponse> items, String nextCursor) { }

    @Data
    @Builder
    public static class ReelSummary {
        private UUID id;
        private String textPreview;
        private String thumbnailUrl;
        private String mediaUrl;
        private Integer durationSeconds;
        private AuthorSummary author;
    }

    @Data
    @Builder
    public static class AuthorSummary {
        private UUID id;
        private String username;
        private String fullName;
        private String avatarUrl;
    }
}
