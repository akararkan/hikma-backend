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
public class ResearchReactionId implements Serializable {

    @Column("research_id")
    private UUID researchId;

    @Column("user_id")
    private UUID userId;
}
