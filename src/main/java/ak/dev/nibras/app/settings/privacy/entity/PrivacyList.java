package ak.dev.nibras.app.settings.privacy.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.privacy.enums.PrivacyListType;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A named custom audience (spec §5). {@link VisibilityLevel#CUSTOM} policies
 * resolve against membership in one of the owner's custom lists.
 */
@Table("privacy_lists")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PrivacyList {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("owner_id")
    private UUID ownerId;

    @Column("name")
    private String name;

    @Column("type")
    @Builder.Default
    private PrivacyListType type = PrivacyListType.CUSTOM;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
