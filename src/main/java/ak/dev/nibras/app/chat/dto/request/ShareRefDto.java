package ak.dev.nibras.app.chat.dto.request;

import lombok.Data;

import java.util.UUID;

/** Reference carried by a {@code SHARE} message: what is shared, never a copy of it. */
@Data
public class ShareRefDto {
    /** POST | REEL | STORY | PROFILE. */
    private String contentType;
    /** Post / reel / story id, or the profile owner's user id. */
    private UUID contentId;
}
