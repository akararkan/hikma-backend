package ak.dev.nibras.app.settings.data.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.settings.data.enums.ExportStatus;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * One personal-data export request (spec §16). Async by necessity — a full
 * export can be gigabytes — so the row tracks status while a worker streams the
 * archive to a file.
 */
@Table("export_jobs")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ExportJob {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    @Column("status")
    @Builder.Default
    private ExportStatus status = ExportStatus.PENDING;

    /** Absolute path of the generated ZIP on the worker host (temp storage). */
    @Column("file_path")
    private String filePath;

    @Column("size_bytes")
    private Long sizeBytes;

    @Column("error_message")
    private String errorMessage;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @Column("ready_at")
    private LocalDateTime readyAt;

    @Column("expires_at")
    private LocalDateTime expiresAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }
}
