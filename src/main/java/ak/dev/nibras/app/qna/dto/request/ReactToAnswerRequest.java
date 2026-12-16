package ak.dev.nibras.app.qna.dto.request;

import ak.dev.nibras.app.qna.enums.AnswerReactionType;
import lombok.Data;

@Data
public class ReactToAnswerRequest {

    private AnswerReactionType reactionType = AnswerReactionType.LIKE;
}
