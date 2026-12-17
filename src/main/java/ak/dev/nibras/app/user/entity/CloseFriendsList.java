package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

@Table("close_friends")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class CloseFriendsList {

    @Id
    private CloseFriendsId id;



    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class CloseFriendsId implements Serializable {
        @Column("owner_id")
 private UUID ownerId;
        @Column("friend_id")
 private UUID friendId;
    }
}
