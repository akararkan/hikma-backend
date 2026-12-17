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

/** A FLAG-severity keyword match — feeds the unified moderation queue. */
@Table("platform_keyword_hits")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PlatformKeywordHit {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("target_type")
    private String targetType;

    @Column("target_ref")
    private String targetRef;

    @Column("author_id")
    private UUID authorId;

    @Column("keyword_normalized")
    private String keywordNormalized;

    @Column("resolved")
    @Builder.Default
    private boolean resolved = false;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
