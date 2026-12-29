package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.BaseAuditEntity;
import ak.dev.nibras.app.common.enums.Language;
import ak.dev.nibras.app.knowledge.entity.Madhhab;
import lombok.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Table("user_profiles")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserProfile extends BaseAuditEntity implements ak.dev.nibras.app.common.jdbc.hydration.LazyOwner<UserProfile> {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** Not a column — read on first use (see {@code UserProfileHydrator}). */
    @Transient
    private User user;

    public UUID getUserId() {
        return user != null ? user.getId() : userId;
    }

    // ── Display identity ──────────────────────────────────────────────────────

    /**
     * Public name shown everywhere. For INSTITUTION/MEDIA accounts this is the
     * organisation name; can differ from User.fname + User.lname.
     */
    @Column("display_name")
    private String displayName;

    @Column("profile_bio")
    private String profileBio;

    /** Text moderation v2: the bio was limited by the text check. Shown to its owner only. Null/false = not limited. */
    @Column("bio_limited")
    private Boolean bioLimited;

    /** Short tagline shown under the name. */
    @Column("self_describer")
    private String selfDescriber;

    @Column("location")
    private String location;

    @Column("is_profile_locked")
    @Builder.Default
    private boolean isProfileLocked = false;

    // ── Media ─────────────────────────────────────────────────────────────────

    @Column("avatar_url")
    private String avatarUrl;

    @Column("avatar_s3_key")
    private String avatarS3Key;

    @Column("cover_image_url")
    private String coverImageUrl;

    @Column("cover_image_s3_key")
    private String coverImageS3Key;

    /** media_assets id when the avatar went through the ingest pipeline; null for legacy uploads. */
    @Column("avatar_media_id")
    private java.util.UUID avatarMediaId;

    /** 150px square micro-thumb of the avatar (pipeline uploads only). */
    @Column("avatar_thumb_url")
    private String avatarThumbUrl;

    /** media_assets id when the cover went through the ingest pipeline; null for legacy uploads. */
    @Column("cover_media_id")
    private java.util.UUID coverMediaId;

    // ── Academic / institutional ──────────────────────────────────────────────

    @Column("academic_title")
    private String academicTitle;

    @Column("institution_name")
    private String institutionName;

    /** Optional — not every user belongs to one madhhab. */
    @Column("madhhab_id")
    @Getter(AccessLevel.NONE)
    private Integer madhhabId;

    /** Not a column — read on first use (see {@code UserProfileHydrator}). */
    @Transient
    private Madhhab madhhab;

    public Integer getMadhhabId() {
        return madhhab != null ? madhhab.getId() : madhhabId;
    }

    @Column("website_url")
    private String websiteUrl;

    // ── Denormalized counters (kept in sync by CounterCache) ──────────────────

    @Column("follower_count")
    @Builder.Default
    private long followerCount = 0L;

    @Column("following_count")
    @Builder.Default
    private long followingCount = 0L;

    @Column("research_count")
    @Builder.Default
    private int researchCount = 0;

    @Column("fatwa_count")
    @Builder.Default
    private int fatwaCount = 0;

    // ── Availability & content preferences ───────────────────────────────────

    @Column("is_for_hire")
    @Builder.Default
    private boolean isForHire = false;

    @Column("content_language")
    @Builder.Default
    private Language contentLanguage = Language.EN;

    /** Incremented via Redis on each profile visit; reconciled daily. */
    @Column("profile_views")
    @Builder.Default
    private long profileViews = 0L;

    // ── Relationships ─────────────────────────────────────────────────────────

    // ── Owned rows (not columns: loaded in bulk by UserProfileHydrator) ───────
    //
    // null = not read yet; the getters below read them on first use.

    @Transient
    @Builder.Default
    @Getter(AccessLevel.NONE)
    private List<UserTopicSpecialization> specializations = new ArrayList<>();

    @Transient
    @Builder.Default
    @Getter(AccessLevel.NONE)
    private List<UserLink> links = new ArrayList<>();

    @Transient
    @Builder.Default
    @Getter(AccessLevel.NONE)
    private List<UserContact> contacts = new ArrayList<>();

    @Transient
    @Builder.Default
    @Getter(AccessLevel.NONE)
    private List<UserAttachment> attachments = new ArrayList<>();

    // ── Relations: read on first use, for the whole result set at once ─────
    //    (see ak.dev.nibras.app.common.jdbc.hydration.LazyRelations)

    public static final int REL_USER = 1, REL_MADHHAB = 2, REL_LISTS = 4;

    @Transient
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private transient ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<UserProfile> lazy;

    @Override
    public void lazy(ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<UserProfile> relations) {
        this.lazy = relations;
        this.user = null;
        this.madhhab = null;
        this.specializations = null;
        this.links = null;
        this.contacts = null;
        this.attachments = null;
    }

    @Override
    public ak.dev.nibras.app.common.jdbc.hydration.LazyRelations<UserProfile> lazy() {
        return lazy;
    }

    public User getUser() {
        if (user == null && userId != null && lazy != null) lazy.load(REL_USER);
        return user;
    }

    public void fillUser(User value) {
        if (user == null) user = value;
    }

    public Madhhab getMadhhab() {
        if (madhhab == null && madhhabId != null && lazy != null) lazy.load(REL_MADHHAB);
        return madhhab;
    }

    public void fillMadhhab(Madhhab value) {
        if (madhhab == null) madhhab = value;
    }

    public List<UserTopicSpecialization> getSpecializations() { loadLists(); return specializations; }
    public List<UserLink> getLinks()                         { loadLists(); return links; }
    public List<UserContact> getContacts()                   { loadLists(); return contacts; }
    public List<UserAttachment> getAttachments()             { loadLists(); return attachments; }

    private void loadLists() {
        if (listsPending() && lazy != null) lazy.load(REL_LISTS);
    }

    /** True while the owned rows (links, contacts, attachments, specializations) have not been read. */
    public boolean listsPending() {
        return links == null || contacts == null || attachments == null || specializations == null;
    }

    /** The four owned lists arrive together; a list the caller already assigned is kept. */
    public void fillLists(List<UserTopicSpecialization> specializations, List<UserLink> links,
                          List<UserContact> contacts, List<UserAttachment> attachments) {
        if (this.specializations == null) this.specializations = specializations;
        if (this.links == null) this.links = links;
        if (this.contacts == null) this.contacts = contacts;
        if (this.attachments == null) this.attachments = attachments;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
        if (madhhab != null) madhhabId = madhhab.getId();
    }
}
