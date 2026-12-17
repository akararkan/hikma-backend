package ak.dev.nibras.app.qna.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One row per (question, user) pair — the user's bookmark of a question.
 * Mirrors {@code PostSave} and {@code ResearchSave} so the front-end can
 * use the same save / unsave / collections pattern across all three modules.
 *
 * <p>Composite PK on {@code (question_id, user_id)} prevents double-saves;
 * an idempotent {@code existsById} check in the service short-circuits the
 * counter bump if the row already exists.</p>
 */
@Table("question_saves")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QuestionSave {

    @Id
    private QuestionSaveId id;



    @Column("collection_name")
    private String collectionName;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
