package ak.dev.nibras.app.media.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.enums.MediaTier;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A media asset and its processing state (spec §20.9). {@code storedBytes} is
 * deliberately denormalised so Section 15's storage report is a single indexed
 * {@code SUM}, never a bucket listing. {@code height}/{@code width} are always
 * within the caps for a READY asset (≤ 1080 short edge for video).
 */
@Table("media_assets")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MediaAsset {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("owner_id")
    private UUID ownerId;

    @Column("type")
    private MediaAssetType type;

    @Column("status")
    @Builder.Default
    private MediaStatus status = MediaStatus.PENDING;

    /** SHA-256 of the original bytes — indexed for dedup (§20.5). */
    @Column("content_hash")
    private String contentHash;

    @Column("original_bytes")
    private Long originalBytes;

    /** Sum of all rendition bytes — powers §15 usage reporting. */
    @Column("stored_bytes")
    @Builder.Default
    private Long storedBytes = 0L;

    @Column("width")
    private Integer width;

    @Column("height")
    private Integer height;

    @Column("duration_ms")
    private Integer durationMs;

    @Column("requested_tier")
    @Builder.Default
    private MediaTier requestedTier = MediaTier.HIGH;

    @Column("blurhash")
    private String blurhash;

    /** Original MIME as declared / detected. */
    @Column("mime")
    private String mime;

    @Column("error_message")
    private String errorMessage;

    /**
     * Processing attempts consumed (worker failures + sweeper republishes).
     * Nullable for rows that predate the column — read via null-safe accessors.
     */
    @Column("processing_attempts")
    @Builder.Default
    private Integer processingAttempts = 0;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("updated_at")
    private LocalDateTime updatedAt;

    /** When the original in {@code raw/} should be deleted (7 days, §20.6). */
    @Column("purge_original_at")
    private LocalDateTime purgeOriginalAt;

    @BeforeInsert
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
    }

    @BeforeUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
