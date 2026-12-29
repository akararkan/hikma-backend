package ak.dev.nibras.app.user.dto.request;

import ak.dev.nibras.app.common.messages.UserMessages;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Admin payload for changing a user's role. There are exactly two roles — {@code USER} and
 * {@code ADMIN} — and ONLY those two are accepted: anything else (including the retired SCHOLAR /
 * RESEARCHER / MODERATOR / SUPPORT / ANALYST names) is rejected with {@code ROLE_INVALID}. The role is
 * carried as text on purpose so the lenient legacy parsing used for stored data can never make an admin
 * request succeed silently.
 *
 * <p>The optional {@link #reason()} is captured in the user's audit trail so future operators can see
 * why a role was changed.</p>
 */
public record AdminChangeRoleRequest(
        @NotNull(message = UserMessages.VAL_ROLE_REQUIRED)
        String role,

        @Size(max = 500, message = UserMessages.VAL_REASON_MAX_500)
        String reason
) {}
