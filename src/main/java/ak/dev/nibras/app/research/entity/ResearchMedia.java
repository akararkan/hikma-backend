package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
import ak.dev.nibras.app.research.enums.MediaType;
import lombok.*;

import java.util.UUID;

@Table("research_media")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchMedia extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    // ── File metadata ─────────────────────────────────────────────────────────

    /** Public CDN / pre-signed URL */
    @Column("file_url")
    private String fileUrl;

    /** S3/R2 object key for management (delete, re-sign) */
    @Column("s3_key")
    private String s3Key;

    /** Original file name as uploaded */
    @Column("original_file_name")
    private String originalFileName;

    /** MIME type e.g. video/mp4, image/png, application/pdf */
    @Column("mime_type")
    private String mimeType;

    @Column("media_type")
    private MediaType mediaType;

    /** File size in bytes */
    @Column("file_size")
    private Long fileSize;

    // ── Display ───────────────────────────────────────────────────────────────

    /** Ordering within the research media gallery */
    @Column("display_order")
    @Builder.Default
    private Integer displayOrder = 0;

    /** Caption / label for this media item */
    @Column("caption")
    private String caption;

    /** Alt text for accessibility (images) */
    @Column("alt_text")
    private String altText;

    // ── Video-specific ────────────────────────────────────────────────────────

    /** Duration in seconds (only for video/audio) */
    @Column("duration_seconds")
    private Integer durationSeconds;

    /** Thumbnail URL (auto-generated or uploaded) */
    @Column("thumbnail_url")
    private String thumbnailUrl;

    /** S3/R2 object key for the thumbnail */
    @Column("thumbnail_s3_key")
    private String thumbnailS3Key;

    /** media_assets id when this file went through the ingest pipeline; null for legacy rows. */
    @Column("media_asset_id")
    private UUID mediaAssetId;

    // ── Image-specific ────────────────────────────────────────────────────────

    @Column("width_px")
    private Integer widthPx;

    @Column("height_px")
    private Integer heightPx;
}
