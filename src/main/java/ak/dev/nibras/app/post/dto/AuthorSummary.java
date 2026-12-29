package ak.dev.nibras.app.post.dto;

import java.util.UUID;

/**
 * Lightweight projection of a post's author. Embedded into every post
 * response so the frontend never has to call {@code /users/{id}} just
 * to render a name/avatar.
 *
 * @param verified the server-side verified flag (approved verification) — drives the check mark next to the name.
 */
public record AuthorSummary(
        UUID    id,
        String  username,
        String  fullName,
        String  profileImage,
        boolean verified
) {
    /** Without the flag (callers that have no lookup at hand) — reads as not verified. */
    public AuthorSummary(UUID id, String username, String fullName, String profileImage) {
        this(id, username, fullName, profileImage, false);
    }
}
