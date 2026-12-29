package ak.dev.nibras.app.research.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import org.springframework.data.annotation.Version;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.common.text.BodyFormat;
import ak.dev.nibras.app.research.enums.ResearchStatus;
import ak.dev.nibras.app.research.enums.ResearchVisibility;
import ak.dev.nibras.app.user.entity.User;
import lombok.*;

import java.time.LocalDateTime;
import java.util.*;

@Table("researches")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Research extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<Research> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    // ── Author ────────────────────────────────────────────────────────────────

    @Column("researcher_id")
    @Getter(AccessLevel.NONE)
    private UUID researcherId;

    /**
     * The author. Not a column — read on first use (see {@code ResearchHydrator});
     * setting it (or building with it) also defines {@link #getResearcherId()}.
     */
    @Transient
    private User researcher;

    public UUID getResearcherId() {
        return researcher != null ? researcher.getId() : researcherId;
    }

    // ── Core fields ───────────────────────────────────────────────────────────

    @Column("title")
    private String title;

    @Column("slug")
    private String slug;

    /**
     * Body source as the author typed it (Markdown, HTML, or plain text — see
     * {@link #bodyFormat}). This is the canonical, round-trippable copy used
     * when the author opens the edit screen.
     */
    @Column("description")
    private String description;

    /**
     * Pre-rendered, OWASP-sanitised HTML of {@link #description}. Generated on
     * write by {@code RichTextService}; safe to inject directly into the DOM.
     * Null for legacy rows; the mapper falls back to escaping the source on read.
     */
    @Column("description_html")
    private String descriptionHtml;

    /** Abstract source — see {@link #description} for the format contract. */
    @Column("abstract_text")
    private String abstractText;

    /** Pre-rendered, sanitised HTML of {@link #abstractText}. */
    @Column("abstract_html")
    private String abstractHtml;

    /**
     * How {@link #description} and {@link #abstractText} should be interpreted.
     * Null = legacy plain-text row written before rich-text support landed.
     */
    @Column("body_format")
    private BodyFormat bodyFormat;

    // ── Nibras code (the paper's official identifier) ─────────────────────────

    /**
     * Sequential number pulled from the DB sequence {@code research_irc_seq}.
     * Assigned on creation. Used to build the Nibras code.
     * Never null after the first save.
     */
    @Column("irc_sequence_number")
    private Long ircSequenceNumber;

    /**
     * The paper's Nibras code: {@code NIBRAS-XXXX-XXXX-XXXX}, e.g. {@code NIBRAS-APJH-DHCM-2N1E}
     * (see {@code NibrasCode}). Assigned on creation, never changes. The column keeps its old name; papers
     * created before 2026-12-27 had an {@code IRC-YYYY-NNNNNN} code, which change set 036 kept in
     * {@code legacy_irc_id}.
     */
    @Column("irc_id")
    private String ircId;

    // ── Video promo (researcher's self-explanation video) ──────────────────────

    @Column("video_promo_url")
    private String videoPromoUrl;

    @Column("video_promo_s3_key")
    private String videoPromoS3Key;

    @Column("video_promo_duration_seconds")
    private Integer videoPromoDurationSeconds;

    @Column("video_promo_thumbnail_url")
    private String videoPromoThumbnailUrl;

    @Column("video_promo_thumbnail_s3_key")
    private String videoPromoThumbnailS3Key;

    // ── Citation ──────────────────────────────────────────────────────────────

    /** Formatted citation text (APA, MLA, etc.) auto-generated or entered */
    @Column("citation")
    private String citation;

    // ── Counters (denormalised for read performance) ──────────────────────────

    @Column("view_count")
    @Builder.Default
    private Long viewCount = 0L;

    @Column("download_count")
    @Builder.Default
    private Long downloadCount = 0L;

    @Column("reaction_count")
    @Builder.Default
    private Long reactionCount = 0L;

    @Column("comment_count")
    @Builder.Default
    private Long commentCount = 0L;

    @Column("save_count")
    @Builder.Default
    private Long saveCount = 0L;

    @Column("share_count")
    @Builder.Default
    private Long shareCount = 0L;

    @Column("citation_count")
    @Builder.Default
    private Long citationCount = 0L;

    // ── Publication lifecycle ─────────────────────────────────────────────────

    @Column("status")
    @Builder.Default
    private ResearchStatus status = ResearchStatus.DRAFT;

    @Column("visibility")
    @Builder.Default
    private ResearchVisibility visibility = ResearchVisibility.PUBLIC;

    @Column("scheduled_publish_at")
    private LocalDateTime scheduledPublishAt;

    @Column("published_at")
    private LocalDateTime publishedAt;

    /**
     * Verdict of the automated text-moderation pass run at {@code publish()}
     * time (docs/moderation/). Kept in its own column rather than as a new
     * {@link ResearchStatus} value: the two axes are independent — a paper held
     * by the classifier is still a DRAFT as far as the author's dashboard,
     * the scheduled publisher and every feed query are concerned, and widening
     * the existing status enum would need an {@code EnumCheckConstraintReconciler}
     * entry on top.
     *
     * <p>Null on every row that predates moderation and on drafts that were
     * never submitted. Anything other than {@code APPROVED} means the paper is
     * readable by its author only.</p>
     */
    @Column("moderation_status")
    private ak.dev.nibras.app.moderation.enums.ModerationStatus moderationStatus;

    @Column("moderation_decided_at")
    private LocalDateTime moderationDecidedAt;

    @Column("deleted_at")
    private LocalDateTime deletedAt;

    // ── SEO / Discoverability ────────────────────────────────────────────────

    @Column("keywords")
    private String keywords;

    @Column("cover_image_url")
    private String coverImageUrl;

    @Column("cover_image_s3_key")
    private String coverImageS3Key;

    // ── Shareable link ───────────────────────────────────────────────────────

    /** Short share token for public URL — e.g. /r/{shareToken} */
    @Column("share_token")
    private String shareToken;

    // ── Allow / disallow toggles ─────────────────────────────────────────────

    @Column("comments_enabled")
    @Builder.Default
    private boolean commentsEnabled = true;

    @Column("downloads_enabled")
    @Builder.Default
    private boolean downloadsEnabled = true;

    // ── Optimistic locking ───────────────────────────────────────────────────

    /**
     * Prevents lost updates under concurrent edits.
     * Spring Data JDBC increments this on every save and rejects a stale write.
     */
    @Version
    @Column("version")
    @Builder.Default
    private Long version = 0L;

    // ── Relations (not columns: loaded in bulk by ResearchHydrator) ───────────
    //
    // Each lives in its own table and is written through its own repository;
    // these lists are the in-memory view of them for mapping and business rules.

    @Transient
    @Builder.Default
    private List<ResearchMedia> mediaFiles = new ArrayList<>();

    @Transient
    @Builder.Default
    private List<ResearchSource> sources = new ArrayList<>();

    @Transient
    @Builder.Default
    private List<ResearchContributor> contributors = new ArrayList<>();

    @Transient
    @Builder.Default
    private Set<ResearchTag> tags = new LinkedHashSet<>();

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (researcher != null) researcherId = researcher.getId();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    public boolean isDeleted()   { return deletedAt != null; }
    public boolean isPublished() { return status == ResearchStatus.PUBLISHED && publishedAt != null; }
    public boolean isDraft()     { return status == ResearchStatus.DRAFT; }

    /**
     * True while the moderation verdict blocks publication — PENDING or
     * IN_REVIEW (still waiting) and REJECTED (refused). Read paths use this to
     * narrow a paper down to its author; a null status is a paper moderation
     * never saw and must stay readable exactly as before.
     */
    public boolean isHeldForModeration() {
        return moderationStatus != null
                && moderationStatus != ak.dev.nibras.app.moderation.enums.ModerationStatus.APPROVED;
    }

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_RESEARCHER = 1, REL_MEDIA = 2, REL_SOURCES = 4, REL_CONTRIBUTORS = 8, REL_TAGS = 16, REL_TOPICS = 32;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Research> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Research> relations) {
        this.lazy = relations;
        this.topics = null;
        this.researcher = null;
        this.mediaFiles = null;
        this.sources = null;
        this.contributors = null;
        this.tags = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<Research> lazy() {
        return lazy;
    }

    public User getResearcher() {
        if (researcher == null && researcherId != null && lazy != null) lazy.load(REL_RESEARCHER);
        return researcher;
    }

    public void fillResearcher(User value) {
        if (researcher == null) researcher = value;
    }

    public List<ResearchMedia> getMediaFiles() {
        if (mediaFiles == null && lazy != null) lazy.load(REL_MEDIA);
        return mediaFiles;
    }

    public void fillMediaFiles(List<ResearchMedia> value) {
        if (mediaFiles == null) mediaFiles = value;
    }

    public List<ResearchSource> getSources() {
        if (sources == null && lazy != null) lazy.load(REL_SOURCES);
        return sources;
    }

    public void fillSources(List<ResearchSource> value) {
        if (sources == null) sources = value;
    }

    public List<ResearchContributor> getContributors() {
        if (contributors == null && lazy != null) lazy.load(REL_CONTRIBUTORS);
        return contributors;
    }

    public void fillContributors(List<ResearchContributor> value) {
        if (contributors == null) contributors = value;
    }

    public Set<ResearchTag> getTags() {
        if (tags == null && lazy != null) lazy.load(REL_TAGS);
        return tags;
    }

    public void fillTags(Set<ResearchTag> value) {
        if (tags == null) tags = value;
    }

    /** Topics this paper is filed under. Not a column — read on first use (see the hydrator). */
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
