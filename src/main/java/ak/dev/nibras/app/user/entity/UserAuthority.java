package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.util.UUID;

@Table("user_authorities")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserAuthority extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /**
     * Spring Security authority string.
     * Examples: ROLE_ADMIN, WRITE_PUBLICATION, REVIEW_SUBMISSION
     */
    @Column("authority")
    private String authority;
}
