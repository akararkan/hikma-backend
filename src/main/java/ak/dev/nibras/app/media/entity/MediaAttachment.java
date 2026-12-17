package ak.dev.nibras.app.media.entity;

import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;
import org.springframework.data.relational.core.mapping.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Links a processing media asset to the domain entity that embedded it, so the
 * ready-dispatcher can notify that surface when the rendition ladder lands
 * (e.g. rewrite a chat message's MediaRef and broadcast). Rows are only written
 * for surfaces that registered a {@code MediaReadyHandler}; read-time hydration
 * surfaces (posts/stories) don't need them.
 */
@Table("media_attachments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MediaAttachment {

    @Id
    private MediaAttachmentId id;

    /** Handler key — matches {@code MediaReadyHandler.surface()} (e.g. CHAT_MESSAGE). */
    @Column("surface")
    private String surface;

    @Column("created_at")
    @InsertOnlyProperty
    private LocalDateTime createdAt;

    @BeforeInsert
    void onCreate() {
        if (createdAt == null) createdAt = LocalDateTime.now();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @EqualsAndHashCode
    public static class MediaAttachmentId implements Serializable {
        @Column("asset_id")
        private UUID assetId;
        /** Surface-scoped entity reference (e.g. the chat message id). */
        @Column("entity_key")
        private String entityKey;
    }
}
