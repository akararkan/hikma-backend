package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.research.enums.SourceType;
import lombok.*;

import java.util.UUID;

@Table("research_sources")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchSource extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    // ── Source details ────────────────────────────────────────────────────────

    @Column("source_type")
    private SourceType sourceType;

    /** Display title / label e.g. "Smith et al. 2024" */
    @Column("title")
    private String title;

    /** Full formatted citation text (APA, MLA, etc.) */
    @Column("citation_text")
    private String citationText;

    /** External URL of the source (used when {@code sourceType == URL}). */
    @Column("url")
    private String url;

    /** ISBN for book sources */
    @Column("isbn")
    private String isbn;

    // ── If the source is an uploaded file ─────────────────────────────────────

    /** S3/R2 URL of the uploaded source file */
    @Column("file_url")
    private String fileUrl;

    /** S3/R2 object key */
    @Column("s3_key")
    private String s3Key;

    /** Original file name */
    @Column("original_file_name")
    private String originalFileName;

    /** MIME type of uploaded source file */
    @Column("mime_type")
    private String mimeType;

    /** File size in bytes */
    @Column("file_size")
    private Long fileSize;

    // ── Ordering ──────────────────────────────────────────────────────────────

    @Column("display_order")
    @Builder.Default
    private Integer displayOrder = 0;
}
