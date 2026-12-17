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
public class UserFollowId implements Serializable {

    @Column("follower_id")
    private UUID followerId;

    @Column("following_id")
    private UUID followingId;
}
