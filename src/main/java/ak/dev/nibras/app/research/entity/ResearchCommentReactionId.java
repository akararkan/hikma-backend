package ak.dev.nibras.app.research.entity;

import org.springframework.data.relational.core.mapping.Column;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class ResearchCommentReactionId implements Serializable {

    @Column("comment_id")
    private UUID commentId;

    @Column("user_id")
    private UUID userId;
}
