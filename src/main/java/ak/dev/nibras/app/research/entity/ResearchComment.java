package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;
import java.util.*;

@Table("research_comments")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ResearchComment extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<ResearchComment> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("research_id")
    private UUID researchId;

    /** The user who posted this comment (any role can comment) */
    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** The author. Not a column — read on first use (see {@code ResearchCommentHydrator}). */
    @Transient
    private User user;

    public UUID getUserId() {
        return user != null ? user.getId() : userId;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
    }

    // ── Nested replies ────────────────────────────────────────────────────────

    /** Parent comment (null = top-level comment) */
    @Column("parent_id")
    private UUID parentId;

    /** Direct replies, oldest first. Not a column — read on first use. */
    @Transient
    @Builder.Default
    private List<ResearchComment> replies = new ArrayList<>();

    // ── Content ───────────────────────────────────────────────────────────────

    @Column("content")
    private String content;

    // ── media attachment (image or video) ────────────────────────────────────
    @Column("media_url")
    private String mediaUrl;

    /** S3/R2 object key for the comment media */
    @Column("media_s3_key")
    private String mediaS3Key;

    @Column("media_type")
    private String mediaType;          // IMAGE or VIDEO

    @Column("media_thumbnail_url")
    private String mediaThumbnailUrl;

    /** S3/R2 object key for the comment media thumbnail */
    @Column("media_thumbnail_s3_key")
    private String mediaThumbnailS3Key;

    // ── voice comment ──────────────────────────────────────────────────────────
    @Column("voice_url")
    private String voiceUrl;

    /** S3/R2 object key for the voice recording. */
    @Column("voice_s3_key")
    private String voiceS3Key;

    @Column("voice_duration_seconds")
    private Integer voiceDurationSeconds;

    /** Number of likes on this comment (denormalised) */
    @Column("like_count")
    @Builder.Default
    private Long likeCount = 0L;

    @Column("reply_count")
    @Builder.Default
    private Long replyCount = 0L;

    /** Whether the comment has been edited */
    @Column("is_edited")
    @Builder.Default
    private boolean isEdited = false;

    @Column("edited_at")
    private LocalDateTime editedAt;

    /** Soft-delete */
    @Column("deleted_at")
    private LocalDateTime deletedAt;

    /** Hidden by post owner or moderator — comment remains in DB but not shown to regular users */
    @Column("is_hidden")
    @Builder.Default
    private boolean isHidden = false;

    @Column("hidden_at")
    private LocalDateTime hiddenAt;

    @Column("hidden_by_user_id")
    private UUID hiddenById;

    // ── Automated moderation (docs/moderation/) ──────────────────────────────

    /**
     * Verdict of the automated text pass. Deliberately separate from
     * {@link #isHidden}: hiding is a human act by the research owner and is
     * reversible from the UI, while this column is machine state the moderation
     * applier owns. Null means the row predates moderation or carried no text
     * to score.
     */
    @Column("moderation_status")
    private ak.dev.nibras.app.moderation.enums.ModerationStatus moderationStatus;

    @Column("moderation_decided_at")
    private LocalDateTime moderationDecidedAt;

    // ── Helpers ───────────────────────────────────────────────────────────────

    public boolean isDeleted()    { return deletedAt != null; }
    public boolean isTopLevel()   { return parentId == null; }

    /** Held or refused by the classifier — readable by its author and the research owner only. */
    public boolean isHeldForModeration() {
        return moderationStatus != null
                && moderationStatus != ak.dev.nibras.app.moderation.enums.ModerationStatus.APPROVED;
    }

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_USER = 1, REL_REPLIES = 2;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchComment> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchComment> relations) {
        this.lazy = relations;
        this.user = null;
        this.replies = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<ResearchComment> lazy() {
        return lazy;
    }

    public User getUser() {
        if (user == null && userId != null && lazy != null) lazy.load(REL_USER);
        return user;
    }

    public void fillUser(User value) {
        if (user == null) user = value;
    }

    public List<ResearchComment> getReplies() {
        if (replies == null && lazy != null) lazy.load(REL_REPLIES);
        return replies;
    }

    public void fillReplies(List<ResearchComment> value) {
        if (replies == null) replies = value;
    }
}
