package ak.dev.nibras.app.user.entity;

import ak.dev.nibras.app.common.jdbc.BeforeUpdate;
import ak.dev.nibras.app.common.jdbc.BeforeInsert;
import org.springframework.data.annotation.Transient;
import ak.dev.nibras.app.common.jdbc.AutoId;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Table;
import ak.dev.nibras.app.common.AuditedAggregate;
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
public class UserProfile extends AuditedAggregate {

    @Id
    @AutoId
    @Column("id")
    private UUID id;

    @Column("user_id")
    @Getter(AccessLevel.NONE)
    private UUID userId;

    /** Not a column — see {@code UserProfileHydrator}. */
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

    /** Not a column — see {@code UserProfileHydrator}. */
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
    // null = not loaded: a profile that came along with a User (User.getProfile())
    // is the row only. Read these through UserProfileRepository.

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

    public List<UserTopicSpecialization> getSpecializations() { return loaded(specializations); }
    public List<UserLink> getLinks()                         { return loaded(links); }
    public List<UserContact> getContacts()                   { return loaded(contacts); }
    public List<UserAttachment> getAttachments()             { return loaded(attachments); }

    /** True when the owned rows are present (a profile read through its repository, or a new one). */
    public boolean relationsLoaded() {
        return links != null;
    }

    /** Called for the row-only profile attached to a User. */
    public void markRelationsUnloaded() {
        specializations = null;
        links = null;
        contacts = null;
        attachments = null;
    }

    private <T> List<T> loaded(List<T> rows) {
        if (rows == null) {
            throw new IllegalStateException("UserProfile " + getId()
                    + ": links / contacts / attachments / specializations are not loaded on a profile reached "
                    + "through User.getProfile() — read the profile through UserProfileRepository");
        }
        return rows;
    }

    @BeforeInsert
    @BeforeUpdate
    void syncForeignKeys() {
        if (user != null) userId = user.getId();
        if (madhhab != null) madhhabId = madhhab.getId();
    }
}
