package ak.dev.nibras.app.settings.privacy.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A per-user hidden keyword (spec §13). Applied at feed assembly (server-side,
 * so the item never reaches the device) and at notification fan-out. The stored
 * value is the <em>normalized</em> form (case-folded, diacritic-stripped,
 * Arabic/Kurdish letter variants unified) so orthography can't trivially bypass
 * the filter — see
 * {@link ak.dev.nibras.app.settings.privacy.service.KeywordNormalizer}.
 */
@Table("hidden_keywords")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class HiddenKeyword {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Original text the user typed, for display in the settings UI. */
    @Column("keyword_display")
    private String keywordDisplay;

    /** Normalized match form. */
    @Column("keyword_normalized")
    private String keywordNormalized;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
