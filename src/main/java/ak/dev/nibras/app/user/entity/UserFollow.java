package ak.dev.nibras.app.user.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import java.util.UUID;
import ak.dev.nibras.app.common.AuditedAggregate;
import lombok.*;

import java.time.LocalDateTime;

@Table("user_follows")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserFollow extends AuditedAggregate {

    @Id
    private UserFollowId id;



    @Column("followed_at")
    @InsertOnlyProperty
    @Builder.Default
    private LocalDateTime followedAt = LocalDateTime.now();
}
