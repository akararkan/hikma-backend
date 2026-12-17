package ak.dev.nibras.app.research.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.research.enums.ReactionType;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

@Table("research_reactions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchReaction extends AuditedAggregate {

    @Id
    private ResearchReactionId id;

    @Column("reaction_type")
    private ReactionType reactionType;
}
