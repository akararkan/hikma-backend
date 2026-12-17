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
 * One-directional, silent mute (spec §13). The muted user is unaware; their
 * content is filtered from the muter's feed while messaging still works. Unlike
 * a block this is not symmetric and severs nothing.
 */
@Table("user_mutes")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserMute {

    @Id
    private UserMuteId id;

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
    @Builder
    @EqualsAndHashCode
    public static class UserMuteId implements Serializable {
        @Column("muter_id")
        private UUID muterId;
        @Column("muted_id")
        private UUID mutedId;
    }
}
