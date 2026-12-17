package ak.dev.nibras.app.qna.entity;

import org.springframework.data.relational.core.mapping.Column;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class AnswerReactionId implements Serializable {

    @Column("answer_id")
    private UUID answerId;

    @Column("user_id")
    private UUID userId;
}
