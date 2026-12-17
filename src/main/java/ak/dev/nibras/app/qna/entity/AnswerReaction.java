package ak.dev.nibras.app.qna.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.qna.enums.AnswerReactionType;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;

@Table("answer_reactions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class AnswerReaction {

    @Id
    private AnswerReactionId id;



    @Column("reaction_type")
    private AnswerReactionType reactionType;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
