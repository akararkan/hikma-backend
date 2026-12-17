package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.user.enums.ContactPlatform;
import lombok.*;

import java.util.UUID;

@Table("user_contacts")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserContact extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("profile_id")
    private UUID profileId;

    @Column("platform")
    private ContactPlatform platform;

    @Column("value")
    private String value;

    @Column("is_public")
    @Builder.Default
    private boolean isPublic = false;
}
