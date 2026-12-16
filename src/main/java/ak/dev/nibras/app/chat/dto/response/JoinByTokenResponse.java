package ak.dev.nibras.app.chat.dto.response;

/** Result of using an invite link: the caller joined the group. */
public record JoinByTokenResponse(
        /** Always JOINED. */
        String status,
        ConversationResponse conversation
) {}
