package ak.dev.nibras.app.user.mapper;

import ak.dev.nibras.app.security.ProfileViewer;
import ak.dev.nibras.app.user.dto.response.*;
import ak.dev.nibras.app.user.entity.*;
import ak.dev.nibras.app.user.enums.BadgeType;
import ak.dev.nibras.app.user.enums.Role;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class UserMapper {

    /** Optimized avatar / cover variants; optional so the mapper stays constructible without the media stack. */
    private ak.dev.nibras.app.media.service.ProfileMediaVariants profileMedia;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProfileMedia(ak.dev.nibras.app.media.service.ProfileMediaVariants profileMedia) { this.profileMedia = profileMedia; }

    /** Private accounts (docs/privacy/PRIVATE_ACCOUNTS.md): fills {@code ProfileResponse.accountPrivate}. Optional. */
    private ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPrivateAccounts(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.user.privacy.PrivateAccounts privateAccounts) {
        this.privateAccounts = privateAccounts;
    }

    /** The server-side verified flag. Optional so the mapper stays constructible without the database. */
    private ak.dev.nibras.app.user.service.VerifiedLookup verifiedLookup;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVerifiedLookup(ak.dev.nibras.app.user.service.VerifiedLookup verifiedLookup) { this.verifiedLookup = verifiedLookup; }

    private boolean verified(UUID id) { return verifiedLookup != null && verifiedLookup.isVerified(id); }

    /**
     * {@link #toResponse(User)} for a list (followers, search, blocked users, …), keyed by user id, shown to the viewer
     * of the current request. Pass users that were read together: their verified flags are read once for all of them.
     */
    public Map<UUID, UserResponse> toResponses(Collection<User> users) {
        return toResponses(users, ProfileViewer.current());
    }

    public Map<UUID, UserResponse> toResponses(Collection<User> users, ProfileViewer viewer) {
        Map<UUID, UserResponse> out = new LinkedHashMap<>();
        java.util.Set<UUID> verifiedIds = verifiedLookup == null ? java.util.Set.of()
                : verifiedLookup.verifiedAmong(users.stream().map(User::getId).toList());   // one query for the list
        java.util.Set<UUID> locked = lockedFor(viewer, users.stream().map(User::getId).toList());   // one query for the list
        for (User u : users) {
            UUID id = u.getId();
            boolean full = viewer.seesPrivateFieldsOf(id);
            UserResponse r = build(u, full, viewer.isSelf(id), verifiedIds.contains(id));
            out.put(id, !full && locked.contains(id) ? r.asPrivateCard() : r);
        }
        return out;
    }

    /**
     * A member as the CURRENT request's viewer may see them: nobody without a token gets e-mail, role or
     * e-mail verification, and a PRIVATE account shows non-followers only its locked-profile header. Self and ADMIN see all.
     */
    public UserResponse toResponse(User u) {
        return toResponse(u, ProfileViewer.current());
    }

    /**
     * @param own true for the account holder's own profile (adds the private fields and profileViews); false is the
     *            current request's viewer, exactly as {@link #toResponse(User)}.
     */
    public UserResponse toResponse(User u, boolean own) {
        return own ? build(u, true, true, verified(u.getId())) : toResponse(u);
    }

    /** The one place that decides what {@code viewer} sees of {@code u}. */
    public UserResponse toResponse(User u, ProfileViewer viewer) {
        UUID id = u.getId();
        boolean full = viewer.seesPrivateFieldsOf(id);
        UserResponse r = build(u, full, viewer.isSelf(id), verified(id));
        return full ? r : applyPrivacy(r, viewer);
    }

    /**
     * The viewer-independent stranger view: no private fields and no private-account reduction. It is what the profile
     * cache holds; {@link #applyPrivacy} then adapts it to each viewer.
     */
    public UserResponse toPublicBase(User u) {
        return build(u, false, false, verified(u.getId()));
    }

    /** Applies the private-account rule to an already built stranger view (never call for self/ADMIN, who see everything). */
    public UserResponse applyPrivacy(UserResponse r, ProfileViewer viewer) {
        if (r == null) return null;
        UserResponse stranger = r.withoutPrivateFields();
        if (viewer.seesPrivateFieldsOf(r.id())) return stranger;
        return lockedFor(viewer, List.of(r.id())).contains(r.id()) ? stranger.asPrivateCard() : stranger;
    }

    /** Which of {@code ids} are PRIVATE accounts this viewer may not see into. Fails closed: an error locks them all. */
    private java.util.Set<UUID> lockedFor(ProfileViewer viewer, Collection<UUID> ids) {
        if (privateAccounts == null || ids.isEmpty()) return java.util.Set.of();
        try {
            return privateAccounts.hiddenFor(viewer.id(), ids);
        } catch (Exception e) {
            return new java.util.HashSet<>(ids);
        }
    }

    private UserResponse build(User u, boolean includeAccountFields, boolean own, boolean verified) {
        UserProfile p = u.getProfile();
        return new UserResponse(
            u.getId(),
            u.getFname(),
            u.getLname(),
            u.getUsername(),
            includeAccountFields ? u.getEmail() : null,
            includeAccountFields ? u.getRole() : null,
            badges(verified),
            verified,
            includeAccountFields ? Boolean.valueOf(u.isEmailVerified()) : null,
            p != null ? toProfileResponse(p, own) : null,
            u.getCreatedAt(),
            status(u, own)
        );
    }

    /** Account status as the API reports it. Restrictions are shown only to the member. */
    public static String status(User u, boolean own) {
        if (u.getDeletedAt() != null) return "DEACTIVATED";
        if (u.isSuspended()) return "SUSPENDED";
        if (own && u.isPostingRestricted()) return "RESTRICTED";
        if (own && !u.isEnabled()) return "UNVERIFIED";
        return "ACTIVE";
    }

    public ProfileResponse toProfileResponse(UserProfile profile, boolean includePrivateFields) {
        UserProfile p = profile;
        Map<UUID, ak.dev.nibras.app.media.service.ProfileMediaVariants.ProfileMedia> media =
                profileMedia == null ? Map.of() : profileMedia.of(p.getAvatarMediaId(), p.getCoverMediaId());
        return new ProfileResponse(
            p.getDisplayName(),
            p.getAvatarUrl(),
            p.getAvatarThumbUrl(),
            p.getCoverImageUrl(),
            // text moderation v2: a LIMITED bio is shown to its owner only
            Boolean.TRUE.equals(p.getBioLimited()) && !includePrivateFields ? null : p.getProfileBio(),
            p.getSelfDescriber(),
            p.getLocation(),
            p.getAcademicTitle(),
            p.getInstitutionName(),
            p.getMadhhab() != null ? p.getMadhhab().getId() : null,
            p.getMadhhab() != null ? p.getMadhhab().getNameEn() : null,
            p.getWebsiteUrl(),
            p.getSpecializations().stream().map(this::toTopicDto).toList(),
            p.getFollowerCount(),
            p.getFollowingCount(),
            p.getResearchCount(),
            p.getFatwaCount(),
            p.isForHire(),
            p.isProfileLocked(),
            p.getContentLanguage() != null ? p.getContentLanguage().name() : null,
            includePrivateFields ? p.getProfileViews() : 0L,
            p.getLinks().stream()
                .filter(UserLink::isPublic)
                .map(this::toLinkResponse)
                .toList(),
            p.getContacts().stream()
                .filter(UserContact::isPublic)
                .map(this::toContactResponse)
                .toList(),
            p.getAttachments().stream()
                .map(this::toAttachmentResponse)
                .toList(),
            p.getAvatarMediaId() == null ? null : media.get(p.getAvatarMediaId()),
            p.getCoverMediaId() == null ? null : media.get(p.getCoverMediaId()),
            accountPrivate(p.getUserId()),
            Boolean.TRUE.equals(p.getBioLimited()) && includePrivateFields ? Boolean.TRUE : null
        );
    }

    private Boolean accountPrivate(UUID userId) {
        if (privateAccounts == null || userId == null) return null;
        try { return privateAccounts.isPrivate(userId); } catch (Exception e) { return null; }
    }

    /**
     * Badges used to be derived from the role (Scholar / Researcher). Those account types no longer
     * exist — every member is a USER — so no role-derived badge is produced. The only badge is VERIFIED,
     * from an approved verification, and it always agrees with the top-level {@code verified} flag.
     */
    public List<BadgeDto> resolveBadges(User user) {
        return badges(verified(user.getId()));
    }

    /** {@code badges}: a single VERIFIED badge for a verified member, otherwise empty. */
    private static List<BadgeDto> badges(boolean verified) {
        return verified ? List.of(new BadgeDto(BadgeType.VERIFIED, "Verified", "primary", "badge-check", 0)) : List.of();
    }

    public TopicDto toTopicDto(UserTopicSpecialization s) {
        return new TopicDto(
            s.getTopic().getId(),
            s.getTopic().getNameEn(),
            s.getTopic().getNameAr(),
            s.getTopic().getNameCkb()
        );
    }

    public UserLinkResponse toLinkResponse(UserLink l) {
        return new UserLinkResponse(
            l.getId(),
            l.getPlatform(),
            l.getDescription(),
            l.getUrl(),
            l.isPublic(),
            l.getDisplayOrder()
        );
    }

    /** Returns all links (public + private) — for the owner's own profile view. */
    public UserLinkResponse toLinkResponseFull(UserLink l) {
        return toLinkResponse(l);
    }

    public UserContactResponse toContactResponse(UserContact c) {
        return new UserContactResponse(
            c.getId(),
            c.getPlatform(),
            c.getValue(),
            c.isPublic()
        );
    }

    public UserAttachmentResponse toAttachmentResponse(UserAttachment a) {
        return new UserAttachmentResponse(
            a.getId(),
            a.getFileUrl(),
            a.getFileName(),
            a.getFileType(),
            a.getFileSize(),
            a.getDescription(),
            a.getCreatedAt()
        );
    }
}
