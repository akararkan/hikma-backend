package ak.dev.nibras.app.post.cassandra.entity;

import lombok.*;
import org.springframework.data.cassandra.core.cql.Ordering;
import org.springframework.data.cassandra.core.cql.PrimaryKeyType;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKeyColumn;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Author's active stories. 24h TTL is set at the table level — Cassandra
 * tombstones the rows automatically, no expiry job needed.
 */
@Table("stories_by_author")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class StoryByAuthorEntity {

    @PrimaryKeyColumn(name = "author_id", type = PrimaryKeyType.PARTITIONED)
    private UUID authorId;

    @PrimaryKeyColumn(name = "created_at", ordinal = 1, type = PrimaryKeyType.CLUSTERED,
                      ordering = Ordering.DESCENDING)
    private Instant createdAt;

    @PrimaryKeyColumn(name = "story_id", ordinal = 2, type = PrimaryKeyType.CLUSTERED)
    private UUID storyId;

    @Column("story_type")    private String  storyType;
    @Column("visibility")    private String  visibility;
    @Column("media_url")     private String  mediaUrl;
    @Column("thumbnail_url") private String  thumbnailUrl;
    /** media_assets id when the story media went through the ingest pipeline. */
    @Column("media_asset_id") private String mediaAssetId;

    // ── Read-time enrichment (serialized in responses, never persisted) ──────

    /** Client variant map (thumb/feed/v720…); filled by the story read paths. */
    @org.springframework.data.annotation.Transient
    private java.util.Map<String, String> variants;

    /** True while the story video's rendition ladder is still being produced. */
    @org.springframework.data.annotation.Transient
    private Boolean mediaProcessing;

    /** Optimized-image placeholder (ThumbHash, ACTIVE pipeline only) and colour, plus the image size — transient, additive. */
    @org.springframework.data.annotation.Transient
    private String thumbhash;

    @org.springframework.data.annotation.Transient
    private String dominantColor;

    @org.springframework.data.annotation.Transient
    private String blurhash;

    @org.springframework.data.annotation.Transient
    private Integer mediaWidth;

    @org.springframework.data.annotation.Transient
    private Integer mediaHeight;
    /** Real length of a video story (read-time, from the media asset); null for photos. */
    @org.springframework.data.annotation.Transient
    private Integer mediaDurationMs;
    @Column("text_content")  private String  textContent;
    /** Create-flow display choices for the story's one item (docs/create/CREATE_FLOW.md section 7.2); null for older stories. */
    @Column("fit_mode")      private String  fitMode;
    @Column("focal_x")       private Double  focalX;
    @Column("focal_y")       private Double  focalY;
    @Column("alt_text")      private String  altText;
    /** Who may reply to this story: EVERYONE, FRIENDS or OFF (null reads as EVERYONE). Playback work, additive. */
    @Column("reply_policy")  private String  replyPolicy;
    /** Whether viewers may save the story to their device (null reads as true). */
    @Column("allow_save")    private Boolean allowSave;
    /** width / height of the story media (read-time, from the media asset); additive. */
    @org.springframework.data.annotation.Transient
    private Double aspectRatio;
    @Column("expires_at")    private Instant expiresAt;

    /**
     * Automated-moderation state. Stories are ephemeral, so the hold ceiling is
     * deliberately short and the fallback is fail-open-shadow — a 24h story that
     * spends its whole life in a queue has effectively been deleted
     * (MODERATION_ROADMAP.md §5.3, §5.6). NULL reads as approved.
     */
    @Column("moderation_status") private String moderationStatus;
}
