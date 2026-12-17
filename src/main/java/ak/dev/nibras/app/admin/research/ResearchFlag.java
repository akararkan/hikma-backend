package ak.dev.nibras.app.admin.research;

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
 * Integrity flag on a research item (research-qna.md §4 — PLAGIARISM/QUALITY
 * review queue). Flags never alter the research itself; they feed the admin
 * review view until resolved.
 */
@Table("research_flags")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ResearchFlag {

    public enum FlagType {PLAGIARISM, QUALITY}

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    @Column("type")
    private FlagType type;

    @Column("note")
    private String note;

    @Column("flagged_by")
    private UUID flaggedBy;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("resolved_at")
    private LocalDateTime resolvedAt;

    @Column("resolution_note")
    private String resolutionNote;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
