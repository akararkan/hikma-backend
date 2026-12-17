package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.util.UUID;

@Table("research_downloads")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchDownload extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    /** Which specific media file was downloaded (nullable = whole research bundle) */
    @Column("media_id")
    private UUID mediaId;

    /** Nullable for anonymous downloads */
    @Column("user_id")
    private UUID userId;

    @Column("ip_address")
    private String ipAddress;
}
