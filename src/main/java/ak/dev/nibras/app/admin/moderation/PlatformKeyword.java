package ak.dev.nibras.app.admin.moderation;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Platform-level keyword blocklist (content-moderation.md §2.7) — enforced at
 * content-create time, unlike the per-user {@code hidden_keywords} which is
 * display-side. Normalized with the same Arabic/Kurdish-aware
 * {@code KeywordNormalizer} so variants can't dodge it.
 *
 * <p>Severity: {@code BLOCK} rejects the content at create;
 * {@code FLAG} lets it publish but emits a moderation-queue hit.</p>
 */
@Table("platform_keywords")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlatformKeyword {

    public enum Severity {FLAG, BLOCK}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("keyword_display")
    private String keywordDisplay;

    @Column("keyword_normalized")
    private String keywordNormalized;

    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column("severity")
    private Severity severity;

    @Column("note")
    private String note;

    @Column("added_by")
    private UUID addedBy;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
