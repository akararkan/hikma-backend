package ak.dev.nibras.app.user.dto.response;

import ak.dev.nibras.app.user.enums.BadgeType;

public record BadgeDto(
    BadgeType type,
    String    label,
    String    colorKey,
    String    icon,
    int       priority
) {}
