package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.research.enums.ReactionType;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;

/**
 * One reaction by one user on a research comment. Mirrors
 * {@link ak.dev.nibras.app.post.entity.PostCommentReaction} so research comments
 * have the same multi-reaction model as posts (LIKE, LOVE, INSIGHTFUL, etc.)
 * rather than a boolean like.
 *
 * <p>Mapped to the legacy {@code research_comment_likes} table — the
 * {@code reaction_type} column is added by Hibernate {@code ddl-auto=update}
 * on next boot. Existing rows have NULL reaction_type and are treated as
 * {@code LIKE} by the service layer for back-compat.</p>
 */
@Table("research_comment_likes")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchCommentReaction {

    @Id
    private ResearchCommentReactionId id;



    @Column("reaction_type")
    private ReactionType reactionType;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
