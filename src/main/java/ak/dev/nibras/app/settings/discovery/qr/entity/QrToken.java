package ak.dev.nibras.app.settings.discovery.qr.entity;

import ak.dev.nibras.app.common.jdbc.AutoId;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A rotatable, opaque QR-discovery token (spec §6). Discovery via QR resolves a
 * signed/opaque token rather than a raw user id: {@code irc://u/{opaque}}. When a
 * user regenerates their QR the old opaque value is replaced, so previously
 * printed codes stop working — that is the point.
 *
 * <p>One active token per user (unique {@code user_id}).</p>
 */
@Table("qr_tokens")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QrToken {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    private UUID userId;

    /** Opaque, unguessable, URL-safe token embedded in the QR code. */
    @Column("opaque_token")
    private String opaqueToken;

    @Column("rotated_at")
    private LocalDateTime rotatedAt;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
        if (rotatedAt == null) rotatedAt = createdAt;
    }
}
