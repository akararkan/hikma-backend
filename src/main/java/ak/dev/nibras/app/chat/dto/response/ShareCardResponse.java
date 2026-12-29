package ak.dev.nibras.app.chat.dto.response;

import java.util.UUID;

/**
 * The card of a {@code SHARE} message, evaluated for the VIEWER at read time. When {@code available} is false only
 * {@code contentType}, {@code contentId} and {@code unavailableReason} are set — no author, caption or thumbnail.
 */
public record ShareCardResponse(
        String contentType,
        UUID contentId,
        boolean available,
        String unavailableReason,
        Author author,
        String label,
        String caption,
        String thumbnailUrl,
        Integer width,
        Integer height,
        Double aspectRatio,
        Long durationMs,
        Integer carouselCount,
        String route) {

    public record Author(UUID id, String username, String fullName, String profileImage) {}

    public static ShareCardResponse unavailable(String type, UUID id, String reason) {
        return new ShareCardResponse(type, id, false, reason, null, null, null, null, null, null, null, null, null, null);
    }
}
