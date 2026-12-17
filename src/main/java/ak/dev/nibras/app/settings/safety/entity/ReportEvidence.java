package ak.dev.nibras.app.settings.safety.entity;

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
 * Snapshot-at-submit evidence (safety-reports.md §3.3): reported content is
 * frozen the moment the FIRST report of a group lands, because the live
 * stores are volatile — comments hard-delete with their reply subtree,
 * stories carry row TTLs, profiles are freely editable. Media bytes are never
 * copied, only references. Append-only; no admin endpoint may mutate it.
 */
@Table("report_evidence")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReportEvidence {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("report_id")
    private UUID reportId;

    @Column("group_key")
    private String groupKey;

    @Column("target_type")
    private String targetType;

    @Column("target_ref")
    private String targetRef;

    @Column("author_id")
    private UUID authorId;

    /** Truncated text of the target at capture time. */
    @Column("content_text")
    private String contentText;

    /** Comma-separated media/R2 references (never the bytes). */
    @Column("media_refs")
    private String mediaRefs;

    /** Live-store state marker at capture ("PUBLISHED", "not captured", …). */
    @Column("entity_state")
    private String entityState;

    @Column("captured_at")
    @InsertOnlyProperty
    private LocalDateTime capturedAt;

    @BeforeInsert
    void onCreate() {
        if (capturedAt == null) capturedAt = LocalDateTime.now();
    }
}
