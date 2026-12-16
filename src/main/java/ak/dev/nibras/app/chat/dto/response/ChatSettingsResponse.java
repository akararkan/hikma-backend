package ak.dev.nibras.app.chat.dto.response;

/** The caller's chat privacy settings. */
public record ChatSettingsResponse(
        boolean readReceiptsEnabled,
        boolean lastSeenVisible,
        boolean typingIndicatorsEnabled
) {}
