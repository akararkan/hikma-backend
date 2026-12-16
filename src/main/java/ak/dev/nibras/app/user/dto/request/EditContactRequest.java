package ak.dev.nibras.app.user.dto.request;

import ak.dev.nibras.app.user.enums.ContactPlatform;
import jakarta.validation.constraints.Size;

public record EditContactRequest(
        ContactPlatform platform,
        @Size(max = 200) String value,
        Boolean isPublic
) {}
