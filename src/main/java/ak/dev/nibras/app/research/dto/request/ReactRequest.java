package ak.dev.nibras.app.research.dto.request;

import ak.dev.nibras.app.research.enums.ReactionType;

public record ReactRequest(
    ReactionType reactionType
) {
    public ReactRequest {
        if (reactionType == null) reactionType = ReactionType.LIKE;
    }

    public ReactRequest() {
        this(ReactionType.LIKE);
    }
}
