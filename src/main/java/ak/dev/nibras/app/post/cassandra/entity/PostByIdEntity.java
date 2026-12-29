package ak.dev.nibras.app.post.cassandra.entity;

import lombok.*;
import org.springframework.data.cassandra.core.mapping.Column;
import org.springframework.data.cassandra.core.mapping.PrimaryKey;
import org.springframework.data.cassandra.core.mapping.Table;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Canonical post record. One row per post_id. Look up by id only.
 * Sibling tables (posts_by_author, feed_by_user, etc.) hold denormalized copies
 * keyed for their respective query patterns.
 */
@Table("posts_by_id")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PostByIdEntity {

    @PrimaryKey
    private UUID id;

    @Column("author_id")     private UUID    authorId;
    @Column("post_type")     private String  postType;
    @Column("status")        private String  status;
    @Column("visibility")    private String  visibility;
    @Column("text_content")  private String  textContent;
    @Column("audio_track_url") private String audioTrackUrl;
    @Column("audio_track_name") private String audioTrackName;
    @Column("location_name") private String  locationName;
    @Column("location_lat")  private Double  locationLat;
    @Column("location_lng")  private Double  locationLng;
    @Column("shared_post_id") private UUID   sharedPostId;
    @Column("share_link")    private String  shareLink;
    @Column("media_urls")    private List<String> mediaUrls;
    @Column("media_types")   private List<String> mediaTypes;
    /** media_assets ids, index-aligned with media_urls; "" for legacy entries. */
    @Column("media_ids")     private List<String> mediaIds;
    /** Server-generated poster frame (JPEG) for the first VIDEO media; null otherwise. */
    @Column("thumbnail_url") private String  thumbnailUrl;
    /** Topic the post is filed under ({@code topics.id}); null when none. Indexed in {@code posts_by_topic}. */
    @Column("topic_id")      private Integer topicId;
    /** Create-flow layout (docs/create/CREATE_FLOW.md section 7): JSON {layout{mode,frameMode,frameRatio,version}, items[{fitMode,focalX,focalY,altText}]}; null for posts created before it. */
    @Column("layout_json")   private String  layoutJson;
    /** Text moderation v2 (docs/moderation/): the caption is "limited" (shown, but kept out of previews, search and guests). NULL = not limited (also every older row). */
    @Column("limited")       private Boolean limited;
    /** Post actions: bumped by every edit / delete / restore (LWT guard). NULL = 0 (every older row). */
    @Column("version")       private Long    version;
    /** Post actions: when the author last changed the words, place or media set. NULL = never edited. */
    @Column("edited_at")     private Instant editedAt;
    /** Post actions: soft delete (status DELETED). Set with {@code purge_after} and {@code status_before_delete}. */
    @Column("deleted_at")    private Instant deletedAt;
    @Column("purge_after")   private Instant purgeAfter;
    @Column("status_before_delete") private String statusBeforeDelete;
    /** Post actions: the author chose "Delete forever" while a report was open; a hidden copy stays for the moderators. */
    @Column("moderator_hold") private Boolean moderatorHold;
    @Column("created_at")    private Instant createdAt;
    @Column("updated_at")    private Instant updatedAt;
}
