package ak.dev.nibras.app.qna.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Table("questions")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Question extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<Question> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("author_id")
    @Getter(AccessLevel.NONE)
    private UUID authorId;

    /** The author. Not a column — read on first use (see {@code QuestionHydrator}). */
    @Transient
    private User author;

    public UUID getAuthorId() {
        return author != null ? author.getId() : authorId;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (author != null) authorId = author.getId();
    }

    /**
     * Normalised tag names ({@code question_tags}). Not a column — read on first use with the
     * row by {@code QuestionHydrator}, written by {@code QuestionRepository.replaceTags}.
     */
    @Transient
    @Builder.Default
    private Set<String> tags = new LinkedHashSet<>();

    @Column("title")
    private String title;

    @Column("body")
    private String body;

    /**
     * Free-text keywords the author adds for discoverability (comma-separated,
     * not normalized). Indexed in Elasticsearch and boosted in global search.
     */
    @Column("keywords")
    private String keywords;

    @Column("status")
    @Builder.Default
    private QuestionStatus status = QuestionStatus.OPEN;

    /**
     * Automated-moderation verdict (docs/moderation/). Deliberately a column of
     * its own rather than another {@link QuestionStatus} value: that enum gates
     * <em>writes</em> (can this still be answered?) while this one gates
     * <em>visibility</em>, and the two move independently — a CLOSED question is
     * still readable, a held one is not.
     *
     * <p>Null means "never scored" — every question that predates the moderation
     * pipeline, plus anything written while it was switched off. Read paths treat
     * null as visible, so turning the classifier on never retroactively hides the
     * archive.</p>
     */
    @Column("moderation_status")
    private ak.dev.nibras.app.moderation.enums.ModerationStatus moderationStatus;

    /** When the verdict above landed — inline at create, or later from the queue/sweeper/admin. */
    /** Optimistic-concurrency version: checked and incremented by every update (see {@code Versions}). */
    @org.springframework.data.annotation.Version
    @Column("version")
    @Builder.Default
    private Long version = 0L;

    @Column("moderation_decided_at")
    private LocalDateTime moderationDecidedAt;

    /**
     * Stamped the first time this question's publication side effects actually
     * ran. The applier needs it to tell a first publication from a re-approval
     * after an edit dipped back into the uncertain band; without it every such
     * edit would re-fire {@code QuestionCreatedEvent}, the activity record and a
     * full mention scan.
     */
    @Column("published_at")
    private LocalDateTime publishedAt;

    @Column("answer_count")
    @Builder.Default
    private Long answerCount = 0L;

    @Column("view_count")
    @Builder.Default
    private Long viewCount = 0L;

    @Column("save_count")
    @Builder.Default
    private Long saveCount = 0L;

    @Column("share_count")
    @Builder.Default
    private Long shareCount = 0L;

    /**
     * DEPRECATED (Q&A v2: accepted answers were removed). The column stays (additive-only policy) but nothing reads or
     * writes it any more.
     */
    @Column("accepted_answer_count")
    @Builder.Default
    private Long acceptedAnswerCount = 0L;

    /** When true, no new answers can be submitted. */
    @Column("answers_locked")
    @Builder.Default
    private boolean answersLocked = false;

    /** Maximum number of answers allowed. Null means unlimited. */
    @Column("max_answers")
    private Integer maxAnswers;

    @Column("deleted_at")
    private LocalDateTime deletedAt;

    public boolean isDeleted() {
        return deletedAt != null;
    }

    /** True while the question is written but not published — visible to its author only. */
    /** Optional cover image: a media asset id (images only). See docs/qna/QNA_V2.md §4. */
    @Column("cover_media_id")
    private UUID coverMediaId;

    public boolean isModerationHeld() {
        return moderationStatus != null && moderationStatus.held();
    }

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_AUTHOR = 1, REL_TAGS = 2, REL_TOPICS = 4, REL_COVER = 8;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Question> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Question> relations) {
        this.lazy = relations;
        this.topics = null;
        this.author = null;
        this.tags = null;
        this.coverLoaded = false;
        this.coverSet = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Question> lazy() {
        return lazy;
    }

    /** Resolved variants of the cover asset (batch-loaded for the whole result set on first use; null = no/deleted asset). */
    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient boolean coverLoaded;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet coverSet;

    public ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet coverSet() {
        if (coverMediaId == null) return null;
        if (!coverLoaded && lazy != null) lazy.load(REL_COVER);
        return coverSet;
    }

    public void fillCover(ak.dev.nibras.app.media.service.MediaVariantHydrator.VariantSet value) {
        if (!coverLoaded) { coverSet = value; coverLoaded = true; }
    }

    public User getAuthor() {
        if (author == null && authorId != null && lazy != null) lazy.load(REL_AUTHOR);
        return author;
    }

    public void fillAuthor(User value) {
        if (author == null) author = value;
    }

    public Set<String> getTags() {
        if (tags == null && lazy != null) lazy.load(REL_TAGS);
        return tags;
    }

    public void fillTags(Set<String> value) {
        if (tags == null) tags = value;
    }

    /** Topics this question is filed under. Not a column — read on first use (see the hydrator). */
    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    @Builder.Default
    private java.util.List<ak.dev.nibras.app.knowledge.topics.TopicRef> topics = new java.util.ArrayList<>();

    public java.util.List<ak.dev.nibras.app.knowledge.topics.TopicRef> getTopics() {
        if (topics == null && lazy != null) lazy.load(REL_TOPICS);
        return topics == null ? java.util.List.of() : topics;
    }

    public void fillTopics(java.util.List<ak.dev.nibras.app.knowledge.topics.TopicRef> value) {
        if (topics == null) topics = value;
    }

    /** After the links were rewritten: the next read sees the stored state. */
    public void setTopics(java.util.List<ak.dev.nibras.app.knowledge.topics.TopicRef> value) {
        this.topics = value;
    }
}
