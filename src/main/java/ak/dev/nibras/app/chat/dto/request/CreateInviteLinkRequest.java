package ak.dev.nibras.app.chat.dto.request;

import ak.dev.nibras.app.common.messages.ChatMessages;
import jakarta.validation.constraints.Positive;
import lombok.Data;

/** Create/rotate a group invite link. Both fields optional (null = no expiry / unlimited uses). */
@Data
public class CreateInviteLinkRequest {

    @Positive(message = ChatMessages.VAL_EXPIRES_IN_HOURS_POSITIVE)
    private Integer expiresInHours;

    @Positive(message = ChatMessages.VAL_MAX_USES_POSITIVE)
    private Integer maxUses;

    /** Joining through THIS link needs an admin's approval (a join request is created instead of joining). */
    private Boolean requiresApproval;
}
