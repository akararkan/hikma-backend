package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.chat.dto.request.ShareRefDto;
import ak.dev.nibras.app.chat.dto.response.ShareCardResponse;
import ak.dev.nibras.app.notify.NscErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Chat share cards by REFERENCE (brief §21): the message stores {@code {"t":"REEL","id":"…"}} and the card is rebuilt for
 * each viewer every time it is read, so deleting the content, making it private or a moderation change turns the card
 * into "This content isn't available" with no author, caption or thumbnail.
 */
@Service
@RequiredArgsConstructor
public class ShareCardService {

    private final ShareableContentService content;
    private final ObjectMapper json;

    /** Validate a reference for SENDING and return the JSON to store. The sender must be able to see AND share it. */
    public String validatedReferenceJson(UUID senderId, ShareRefDto ref) {
        if (ref == null || ref.getContentId() == null || ref.getContentType() == null)
            throw NscErrors.badRequest(NscErrors.SHARE_CONTENT_NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND_MSG);
        ShareContentType type = ShareContentType.parse(ref.getContentType())
                .filter(t -> t != ShareContentType.TAG)
                .orElseThrow(() -> NscErrors.badRequest(NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG));
        ShareableContent c = content.resolve(type, ref.getContentId(), senderId);
        if (!c.found()) throw NscErrors.of(HttpStatus.NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND, NscErrors.SHARE_CONTENT_NOT_FOUND_MSG);
        ShareMatrix.Options o = ShareService.optionsFor(c, false);
        if (!c.available() || !o.shareable() || !o.allowed().sendInApp())
            throw NscErrors.of(HttpStatus.FORBIDDEN, NscErrors.SHARE_NOT_ALLOWED, NscErrors.SHARE_NOT_ALLOWED_MSG);
        return "{\"t\":\"" + type.name() + "\",\"id\":\"" + ref.getContentId() + "\"}";
    }

    /** The card for this viewer. Anonymous / unknown viewer ⇒ unavailable (fail closed). */
    public ShareCardResponse cardFor(String shareJson, UUID viewerId) {
        ShareContentType type = null;
        UUID id = null;
        try {
            JsonNode n = json.readTree(shareJson);
            type = ShareContentType.parse(n.path("t").asText()).orElse(null);
            id = UUID.fromString(n.path("id").asText());
        } catch (Exception e) {
            return ShareCardResponse.unavailable(type == null ? null : type.name(), id, "NOT_FOUND");
        }
        if (type == null) return ShareCardResponse.unavailable(null, id, "NOT_FOUND");
        if (viewerId == null) return ShareCardResponse.unavailable(type.name(), id, "NOT_VISIBLE");
        ShareableContent c = content.resolve(type, id, viewerId);
        if (!c.available() || !c.approved()) {
            return ShareCardResponse.unavailable(type.name(), id, reason(c));
        }
        return new ShareCardResponse(type.name(), id, true, null,
                new ShareCardResponse.Author(c.authorId(), c.authorUsername(), c.authorFullName(), c.authorAvatar()),
                type.name(), c.caption(), c.thumbnailUrl(), c.width(), c.height(), c.aspectRatio(), c.durationMs(),
                c.carouselCount(), routeOf(type, id));
    }

    static String reason(ShareableContent c) {
        if (c.unavailable() != null) return c.unavailable().name();
        if (!c.found()) return "NOT_FOUND";
        if (!c.approved()) return "NOT_APPROVED";
        return "NOT_VISIBLE";
    }

    public static String routeOf(ShareContentType type, UUID id) {
        return switch (type) {
            case POST -> "/posts/" + id;
            case REEL -> "/reels/" + id;
            case STORY -> "/stories/" + id;
            case PROFILE -> "/users/" + id;
            case TAG -> null;
        };
    }
}
