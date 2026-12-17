package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.user.enums.LinkPlatform;
import lombok.*;

import java.util.UUID;

@Table("user_links")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserLink extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("profile_id")
    private UUID profileId;

    @Column("platform")
    private LinkPlatform platform;

    @Column("description")
    private String description;

    @Column("url")
    private String url;

    @Column("is_public")
    @Builder.Default
    private boolean isPublic = true;

    @Column("display_order")
    @Builder.Default
    private int displayOrder = 0;
}
