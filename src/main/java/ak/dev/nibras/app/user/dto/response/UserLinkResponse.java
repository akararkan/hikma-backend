package ak.dev.nibras.app.user.dto.response;


import ak.dev.nibras.app.user.enums.LinkPlatform;

import java.util.UUID;

public record UserLinkResponse(
        UUID id,
        LinkPlatform platform,
        String       description,
        String       url,
        boolean      isPublic,
        int          displayOrder
) {}
