package ak.dev.nibras.app.research.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

@Table("research_saves")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchSave extends BaseAuditEntity {

    @Id
    private ResearchSaveId id;

    /** Optional: user can organise saves into collections */
    @Column("collection_name")
    private String collectionName;
}
