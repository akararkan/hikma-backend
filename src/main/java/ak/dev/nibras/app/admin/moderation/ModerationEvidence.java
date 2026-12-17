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
 * Pre-deletion snapshot store (content-moderation.md §2.4/§2.5): comments are
 * hard-deleted with their reply subtree and stories TTL out, so evidence must
 * be frozen BEFORE the destructive action. Media bytes are never copied —
 * only text + media references. Append-only; no admin endpoint may mutate it.
 */
@Table("moderation_evidence")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ModerationEvidence {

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

    /** JSON snapshot of the content at capture time (text fields, counters). */
    @Column("payload")
    private String payload;

    /** Comma-separated media/R2 references (never the bytes). */
    @Column("media_refs")
    private String mediaRefs;

    @Column("captured_by")
    private UUID capturedBy;

    @Column("captured_at")
    @InsertOnlyProperty
    private LocalDateTime capturedAt;

    @BeforeInsert
    void onCreate() {
        if (capturedAt == null) capturedAt = LocalDateTime.now();
    }
}
