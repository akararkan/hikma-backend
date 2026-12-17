package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.UUID;

@Table("research_tags")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchTag extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    /** Normalised tag name (lowercase, trimmed) */
    @Column("tag_name")
    private String tagName;
}
