package ak.dev.nibras.app.media.entity;

import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import lombok.*;

import java.io.Serializable;
import java.util.UUID;

/**
 * One produced rendition of a {@link MediaAsset} (spec §20.9). Composite key
 * {@code (mediaId, label)}. Object keys embed the content hash
 * ({@code media/{hash}/1080p.mp4}) so responses are immutable-cacheable.
 *
 * <p>Labels: {@code 1080p | 720p | 480p | 360p | avif | webp | jpeg | poster |
 * captions | hls | original}.</p>
 */
@Table("media_renditions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MediaRendition {

    @Id
    private MediaRenditionId id;

    @Column("object_key")
    private String objectKey;

    @Column("url")
    private String url;

    @Column("bytes")
    private Long bytes;

    @Column("width")
    private Integer width;

    @Column("height")
    private Integer height;

    @Column("mime")
    private String mime;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @EqualsAndHashCode
    public static class MediaRenditionId implements Serializable {
        @Column("media_id")
        private UUID mediaId;
        @Column("label")
        private String label;
    }
}
