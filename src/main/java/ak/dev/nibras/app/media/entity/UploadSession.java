package ak.dev.nibras.app.media.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/**
 * A chunked/resumable upload in flight. The row carries ownership + policy
 * facts; the received chunks themselves live on local disk under
 * {@code media.uploads.session-dir}/{id}/ — the directory listing is the
 * source of truth for which chunks have arrived (no bitmap to keep in sync).
 * A row's existence means the session is open: complete/cancel delete it, the
 * TTL sweeper reaps the rest. Surface is stored as plain text (not an enum
 * column) so widening {@code MediaSurface} never trips a CHECK constraint.
 */
@Table("upload_sessions")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UploadSession {

    @Id
    @Column("id")
    private UUID id;

    @Column("owner_id")
    private UUID ownerId;

    /** {@link ak.dev.nibras.app.media.enums.MediaSurface} name. */
    @Column("surface")
    private String surface;

    @Column("file_name")
    private String fileName;

    @Column("mime")
    private String mime;

    @Column("total_bytes")
    private long totalBytes;

    @Column("chunk_bytes")
    private long chunkBytes;

    @Column("total_chunks")
    private int totalChunks;

    @Column("created_at")
    private Instant createdAt;

    @Column("expires_at")
    private Instant expiresAt;
}
