package ak.dev.nibras.app.common.exception;

import java.util.UUID;

/**
 * {@code 400 CONTENT_REJECTED} from text moderation v2: the existing envelope plus {@code messageKey}, {@code decisionId} and {@code appealable}
 * (docs/moderation/DESIGN.md section 3). Old apps read {@code errorCode}/{@code message} as before and ignore the rest. Nothing here is a word, a
 * score or a reason.
 */
public class ContentRejectedException extends BadRequestException {

    private final String messageKey;
    private final UUID decisionId;
    private final boolean appealable;

    public ContentRejectedException(String message, String errorCode, String messageKey, UUID decisionId, boolean appealable) {
        super(message, errorCode);
        this.messageKey = messageKey;
        this.decisionId = decisionId;
        this.appealable = appealable;
    }

    public String getMessageKey() {
        return messageKey;
    }

    public UUID getDecisionId() {
        return decisionId;
    }

    public boolean isAppealable() {
        return appealable;
    }
}
