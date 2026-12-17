package ak.dev.nibras.app.qna.entity;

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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Table("question_answers")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QuestionAnswer extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<QuestionAnswer> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("question_id")
    @Getter(AccessLevel.NONE)
    private UUID questionId;

    /** The question this answers. Not a column — read on first use (see {@code QuestionAnswerHydrator}). */
    @Transient
    private Question question;

    public UUID getQuestionId() {
        return question != null ? question.getId() : questionId;
    }

    @Column("author_id")
    @Getter(AccessLevel.NONE)
    private UUID authorId;

    /** The author. Not a column — read on first use (see {@code QuestionAnswerHydrator}). */
    @Transient
    private User author;

    public UUID getAuthorId() {
        return author != null ? author.getId() : authorId;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (author != null) authorId = author.getId();
        if (question != null) questionId = question.getId();
    }

    /** Null = top-level answer; non-null = reanswer (reply) under another answer. */
    @Column("parent_answer_id")
    private UUID parentAnswerId;

    /**
     * The answer this reply was actually aimed at — captured BEFORE depth-1
     * hoisting, so when a reply-to-a-reply is hoisted to a sibling of the root,
     * we still know who/what it was replying to. Lets the UI render "replying to
     * @X" natively. Equals {@code parentAnswer} when replying to a top-level
     * answer; null for top-level answers.
     */
    @Column("reply_to_answer_id")
    private UUID replyToAnswerId;

    /** Author of {@link #replyToAnswerId} — the "@X" the reply addresses. */
    @Column("reply_to_user_id")
    private UUID replyToUserId;

    @Column("body")
    private String body;

    // ── Media attachments ───────────────────────────────────────
    @Column("media_url")
    private String mediaUrl;

    /** S3/R2 object key for the media file */
    @Column("media_s3_key")
    private String mediaS3Key;

    @Column("media_type")
    private String mediaType;       // IMAGE, VIDEO

    @Column("media_thumbnail_url")
    private String mediaThumbnailUrl;

    /** S3/R2 object key for the media thumbnail */
    @Column("media_thumbnail_s3_key")
    private String mediaThumbnailS3Key;

    // ── Voice recording ──────────────────────────────────────────
    @Column("voice_url")
    private String voiceUrl;

    /** S3/R2 object key for the voice recording */
    @Column("voice_s3_key")
    private String voiceS3Key;

    @Column("voice_duration_seconds")
    private Integer voiceDurationSeconds;

    // ── Links ────────────────────────────────────────────────────
    @Column("links")
    private String links;           // comma-separated URLs

    // ── Status ───────────────────────────────────────────────────
    @Column("reaction_count")
    @Builder.Default
    private Long reactionCount = 0L;

    /**
     * Denormalised count of non-deleted reanswers under this answer — mirrors
     * {@code PostComment.replyCount} so listings can render thread sizes
     * without a per-row count query.
     */
    @Column("reply_count")
    @Builder.Default
    private Long replyCount = 0L;

    @Column("is_accepted")
    @Builder.Default
    private boolean accepted = false;

    @Column("is_edited")
    @Builder.Default
    private boolean edited = false;

    @Column("edited_at")
    private LocalDateTime editedAt;

    @Column("deleted_at")
    private LocalDateTime deletedAt;

    // ── Automated moderation (docs/moderation/) ──────────────────
    /**
     * Verdict on this answer's text. Null means "never scored" — every answer
     * that predates the pipeline — and reads treat null as visible so switching
     * the classifier on does not retroactively hide the archive. Reanswers carry
     * the same column; a reply is just an answer with a parent.
     */
    @Column("moderation_status")
    private ak.dev.nibras.app.moderation.enums.ModerationStatus moderationStatus;

    @Column("moderation_decided_at")
    private LocalDateTime moderationDecidedAt;

    /**
     * Stamped the first time this answer was actually published. Answer counts
     * are deferred to publication, so the applier has to distinguish a first
     * approval (bump {@code question.answerCount} / the parent's
     * {@code replyCount}) from a re-approval after an edit put the answer back
     * under review (counters already reflect it).
     */
    @Column("published_at")
    private LocalDateTime publishedAt;

    // ── Relations (not columns: loaded in bulk by QuestionAnswerHydrator) ────

    /** Direct replies, oldest first. */
    @Transient
    @Builder.Default
    private List<QuestionAnswer> replies = new ArrayList<>();

    @Transient
    @Builder.Default
    private List<AnswerAttachment> attachments = new ArrayList<>();

    @Transient
    @Builder.Default
    private List<AnswerSource> sources = new ArrayList<>();

    public boolean isDeleted() {
        return deletedAt != null;
    }

    /** True while the answer is written but not published — visible to its author only. */
    public boolean isModerationHeld() {
        return moderationStatus != null && moderationStatus.held();
    }

    public void incrementReactions() {
        this.reactionCount = (this.reactionCount == null ? 0L : this.reactionCount) + 1L;
    }

    public void decrementReactions() {
        if (this.reactionCount != null && this.reactionCount > 0) {
            this.reactionCount--;
        }
    }

    public void incrementReplies() {
        this.replyCount = (this.replyCount == null ? 0L : this.replyCount) + 1L;
    }

    public void decrementReplies() {
        if (this.replyCount != null && this.replyCount > 0) {
            this.replyCount--;
        }
    }

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_QUESTION = 1, REL_AUTHOR = 2, REL_REPLIES = 4, REL_ATTACHMENTS = 8, REL_SOURCES = 16;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<QuestionAnswer> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<QuestionAnswer> relations) {
        this.lazy = relations;
        this.question = null;
        this.author = null;
        this.replies = null;
        this.attachments = null;
        this.sources = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<QuestionAnswer> lazy() {
        return lazy;
    }

    public Question getQuestion() {
        if (question == null && questionId != null && lazy != null) lazy.load(REL_QUESTION);
        return question;
    }

    public void fillQuestion(Question value) {
        if (question == null) question = value;
    }

    public User getAuthor() {
        if (author == null && authorId != null && lazy != null) lazy.load(REL_AUTHOR);
        return author;
    }

    public void fillAuthor(User value) {
        if (author == null) author = value;
    }

    public List<QuestionAnswer> getReplies() {
        if (replies == null && lazy != null) lazy.load(REL_REPLIES);
        return replies;
    }

    public void fillReplies(List<QuestionAnswer> value) {
        if (replies == null) replies = value;
    }

    public List<AnswerAttachment> getAttachments() {
        if (attachments == null && lazy != null) lazy.load(REL_ATTACHMENTS);
        return attachments;
    }

    public void fillAttachments(List<AnswerAttachment> value) {
        if (attachments == null) attachments = value;
    }

    public List<AnswerSource> getSources() {
        if (sources == null && lazy != null) lazy.load(REL_SOURCES);
        return sources;
    }

    public void fillSources(List<AnswerSource> value) {
        if (sources == null) sources = value;
    }
}
