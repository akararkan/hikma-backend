package ak.dev.nibras.app.user.dto.response;

import java.util.List;

public record ProfileResponse(
    String  displayName,
    String  avatarUrl,
    /** 150px square micro-thumb of the avatar (pipeline uploads); null on legacy avatars. */
    String  avatarThumbUrl,
    String  coverImageUrl,
    String  profileBio,
    String  selfDescriber,
    String  location,
    String  academicTitle,
    String  institutionName,
    Integer madhhabId,
    String  madhhabName,
    String  websiteUrl,
    List<TopicDto>               specializations,
    long    followerCount,
    long    followingCount,
    int     researchCount,
    int     fatwaCount,
    boolean isForHire,
    boolean isProfileLocked,
    String  contentLanguage,
    long    profileViews,
    List<UserLinkResponse>       links,
    List<UserContactResponse>    contacts,
    List<UserAttachmentResponse> attachments,
    /** Optimized avatar / cover (opt* variants, ThumbHash, colour) — null unless the image pipeline is ACTIVE. Additive. */
    ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia avatarMedia,
    ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia coverMedia,
    /** The owner's account is PRIVATE (docs/privacy/PRIVATE_ACCOUNTS.md §4.3); null when unknown. Additive. */
    Boolean accountPrivate,
    /** Text moderation v2: the bio was limited. Set only on the owner's own view (strangers get no bio and no flag); null otherwise, so it is omitted. */
    Boolean bioLimited
) {
    public ProfileResponse(String displayName, String avatarUrl, String avatarThumbUrl, String coverImageUrl, String profileBio,
                           String selfDescriber, String location, String academicTitle, String institutionName, Integer madhhabId,
                           String madhhabName, String websiteUrl, List<TopicDto> specializations, long followerCount, long followingCount,
                           int researchCount, int fatwaCount, boolean isForHire, boolean isProfileLocked, String contentLanguage,
                           long profileViews, List<UserLinkResponse> links, List<UserContactResponse> contacts,
                           List<UserAttachmentResponse> attachments,
                           ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia avatarMedia,
                           ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia coverMedia, Boolean accountPrivate) {
        this(displayName, avatarUrl, avatarThumbUrl, coverImageUrl, profileBio, selfDescriber, location, academicTitle, institutionName,
                madhhabId, madhhabName, websiteUrl, specializations, followerCount, followingCount, researchCount, fatwaCount, isForHire,
                isProfileLocked, contentLanguage, profileViews, links, contacts, attachments, avatarMedia, coverMedia, accountPrivate, null);
    }

    /** The shape before private accounts (with optimized media), kept so existing callers compile unchanged. */
    public ProfileResponse(String displayName, String avatarUrl, String avatarThumbUrl, String coverImageUrl, String profileBio,
                           String selfDescriber, String location, String academicTitle, String institutionName, Integer madhhabId,
                           String madhhabName, String websiteUrl, List<TopicDto> specializations, long followerCount, long followingCount,
                           int researchCount, int fatwaCount, boolean isForHire, boolean isProfileLocked, String contentLanguage,
                           long profileViews, List<UserLinkResponse> links, List<UserContactResponse> contacts,
                           List<UserAttachmentResponse> attachments,
                           ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia avatarMedia,
                           ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia coverMedia) {
        this(displayName, avatarUrl, avatarThumbUrl, coverImageUrl, profileBio, selfDescriber, location, academicTitle, institutionName,
                madhhabId, madhhabName, websiteUrl, specializations, followerCount, followingCount, researchCount, fatwaCount, isForHire,
                isProfileLocked, contentLanguage, profileViews, links, contacts, attachments, avatarMedia, coverMedia, null, null);
    }

    /** The pre-optimization shape, kept so existing callers compile unchanged. */
    public ProfileResponse(String displayName, String avatarUrl, String avatarThumbUrl, String coverImageUrl, String profileBio,
                           String selfDescriber, String location, String academicTitle, String institutionName, Integer madhhabId,
                           String madhhabName, String websiteUrl, List<TopicDto> specializations, long followerCount, long followingCount,
                           int researchCount, int fatwaCount, boolean isForHire, boolean isProfileLocked, String contentLanguage,
                           long profileViews, List<UserLinkResponse> links, List<UserContactResponse> contacts,
                           List<UserAttachmentResponse> attachments) {
        this(displayName, avatarUrl, avatarThumbUrl, coverImageUrl, profileBio, selfDescriber, location, academicTitle, institutionName,
                madhhabId, madhhabName, websiteUrl, specializations, followerCount, followingCount, researchCount, fatwaCount, isForHire,
                isProfileLocked, contentLanguage, profileViews, links, contacts, attachments, null, null, null, null);
    }

    /**
     * The locked-profile header of a PRIVATE account for a viewer who may not see its content: identity, bio and counts stay
     * (docs/privacy/PRIVATE_ACCOUNTS.md §2); links, contacts, attachments, work and place details do not.
     */
    public ProfileResponse asPrivateCard() {
        return new ProfileResponse(displayName, avatarUrl, avatarThumbUrl, coverImageUrl, profileBio,
                null, null, null, null, null, null, null, List.of(),
                followerCount, followingCount, researchCount, fatwaCount, isForHire, isProfileLocked, contentLanguage,
                0L, List.of(), List.of(), List.of(), avatarMedia, coverMedia, Boolean.TRUE, null);
    }
}
