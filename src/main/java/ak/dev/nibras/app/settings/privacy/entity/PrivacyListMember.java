package ak.dev.nibras.app.settings.privacy.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Membership edge for a {@link PrivacyList}. Composite key {@code (listId, memberId)}.
 */
@Table("privacy_list_members")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PrivacyListMember {

    @Id
    private PrivacyListMemberId id;

    @Column("added_at")
    @InsertOnlyProperty
    private LocalDateTime addedAt;

    @BeforeInsert
    void onCreate() {
        if (addedAt == null) addedAt = LocalDateTime.now();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @EqualsAndHashCode
    public static class PrivacyListMemberId implements Serializable {
        @Column("list_id")
        private UUID listId;
        @Column("member_id")
        private UUID memberId;
    }
}
