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
public class QuestionSaveId implements Serializable {

    @Column("question_id")
    private UUID questionId;

    @Column("user_id")
    private UUID userId;
}
