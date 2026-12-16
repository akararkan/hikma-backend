package ak.dev.nibras.app.chat.dto.request;

import ak.dev.nibras.app.common.messages.ChatMessages;
import jakarta.validation.constraints.NotEmpty;
import lombok.Data;

import java.util.List;

/** Cast (or change) a poll vote. Multiple indexes only when the poll allows it. */
@Data
public class PollVoteRequest {

    @NotEmpty(message = ChatMessages.VAL_POLL_VOTE_PICK_ONE)
    private List<Integer> optionIndexes;
}
