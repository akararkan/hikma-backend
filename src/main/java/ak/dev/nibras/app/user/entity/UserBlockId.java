package ak.dev.nibras.app.user.entity;

import org.springframework.data.relational.core.mapping.Column;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@EqualsAndHashCode
public class UserBlockId implements Serializable {

    @Column("blocker_id")
    private UUID blockerId;

    @Column("blocked_id")
    private UUID blockedId;
}
