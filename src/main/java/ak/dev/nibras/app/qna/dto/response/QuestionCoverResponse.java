package ak.dev.nibras.app.qna.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Map;
import java.util.UUID;

/**
 * A question's optional cover image (docs/qna/QNA_V2.md §4). Never carries an original upload: {@code url} is the best
 * optimized display variant. While the cover waits for moderation, everyone except the author gets NO cover at all; the
 * author gets this object with {@code status = PENDING_REVIEW} and no {@code url} (the file is not servable yet).
 * {@code status} is only sent to the author ({@code null} otherwise, omitted by the global NON_NULL inclusion).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record QuestionCoverResponse(
        UUID mediaId,
        String url,
        Integer width,
        Integer height,
        Double aspectRatio,
        String blurHash,
        String thumbhash,
        String dominantColor,
        Map<String, String> variants,
        /** Author only: PENDING_REVIEW | APPROVED | REJECTED. */
        String status) {
}
