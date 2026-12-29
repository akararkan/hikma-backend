package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.enums.Language;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.UserMessages;
import ak.dev.nibras.app.knowledge.entity.Madhhab;
import ak.dev.nibras.app.knowledge.entity.Topic;
import ak.dev.nibras.app.knowledge.repository.MadhhabRepository;
import ak.dev.nibras.app.knowledge.repository.TopicRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import ak.dev.nibras.app.security.ProfileViewer;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.user.dto.request.UpdateSpecializationsRequest;
import ak.dev.nibras.app.user.dto.request.UpdateUserProfileRequest;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.entity.UserTopicSpecialization;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.UserProfileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class UserProfileServiceImpl implements UserProfileService {

    private final UserRepository        userRepository;
    private final UserProfileRepository profileRepository;
    private final MadhhabRepository     madhhabRepository;
    private final TopicRepository       topicRepository;

    private ak.dev.nibras.app.feed.reels.viewer.HandleGuard handleGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHandleGuard(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.feed.reels.viewer.HandleGuard g) {
        this.handleGuard = g;
    }
    /** Text moderation v2 (optional): checks every changed text field BEFORE any is applied. Absent or mode off = nothing changes. */
    private ak.dev.nibras.app.moderation.text.service.ProfileTextGate textGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTextGate(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.moderation.text.service.ProfileTextGate g) {
        this.textGate = g;
    }
    private final UserMapper            userMapper;
    private final PublicProfileReader   publicProfiles;
    private final S3StorageService      s3;
    private final ak.dev.nibras.app.media.service.MediaIngestService mediaIngest;
    private final ak.dev.nibras.app.user.search.service.UserSearchService userSearch;
    private final ak.dev.nibras.app.admin.analytics.FunnelTracker funnelTracker;

    private static final String AVATAR_PREFIX = "users/avatars";
    private static final String COVER_PREFIX  = "users/covers";
    private static final List<String> ALLOWED_IMAGE_TYPES =
        Arrays.asList("image/jpeg", "image/png", "image/webp", "image/gif");

    // ══════════════════════════════════════════════════════════════════════════
    //  READ
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional(readOnly = true)
    public UserResponse getPublicProfile(UUID userId) {
        ProfileViewer viewer = ProfileViewer.current();
        if (viewer.seesPrivateFieldsOf(userId)) {
            // the account holder and ADMIN: a fresh, full view; never the shared cache entry
            return userMapper.toResponse(findActiveOrThrow(userId), viewer);
        }
        UserResponse stranger = publicProfiles.strangerView(userId);
        // a suspended account is the same 404 as a missing one (the cache entry lives at most 5 minutes)
        if ("SUSPENDED".equals(stranger.status())) throw new ResourceNotFoundException("User", "id", userId);
        return userMapper.applyPrivacy(stranger, viewer);
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse getMyProfile() {
        User user = findActiveOrThrow(authenticatedUserId());
        return userMapper.toResponse(user, true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  UPDATE PROFILE FIELDS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse updateMyProfile(UpdateUserProfileRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        int changes = 0;
        String newDisplayName = req.displayName() == null ? null : (handleGuard != null ? handleGuard.sanitizeDisplayName(req.displayName())
                // spec §3.2: no hidden direction controls, zero-width tricks, invisible-only names or fake badges
                : ak.dev.nibras.app.feed.reels.viewer.DisplayNames.sanitize(req.displayName(), 50, true));

        // Text moderation v2: EVERY changed text field is checked before any is applied or saved, so a refusal never leaves a half-saved
        // profile (the old two-request flow could save the first and refuse the second). A field that did not change is not checked again.
        // Mode off (the default for every surface) answers CLEAN without reading anything.
        Boolean bioLimited = null;                       // null = the bio did not change
        if (textGate != null) {
            if (newDisplayName != null && !newDisplayName.equals(profile.getDisplayName())) textGate.check(myId, "display_name", "display_name", newDisplayName);
            if (req.profileBio() != null && !req.profileBio().equals(profile.getProfileBio())) {
                bioLimited = textGate.check(myId, "bio", "bio", req.profileBio()) == ak.dev.nibras.app.moderation.text.service.ProfileTextGate.Verdict.LIMITED;
            }
            if (req.selfDescriber() != null && !req.selfDescriber().equals(profile.getSelfDescriber())) textGate.check(myId, "bio", "self_describer", req.selfDescriber());
            if (req.location() != null && !req.location().equals(profile.getLocation())) textGate.check(myId, "bio", "location", req.location());
            if (req.academicTitle() != null && !req.academicTitle().equals(profile.getAcademicTitle())) textGate.check(myId, "bio", "academic_title", req.academicTitle());
            if (req.institutionName() != null && !req.institutionName().equals(profile.getInstitutionName())) textGate.check(myId, "bio", "institution", req.institutionName());
        }

        if (newDisplayName != null) { profile.setDisplayName(newDisplayName); changes++; }
        if (req.profileBio()      != null) {
            profile.setProfileBio(req.profileBio());
            if (bioLimited != null) profile.setBioLimited(bioLimited ? Boolean.TRUE : Boolean.FALSE);   // the flag follows the NEW text
            changes++;
        }
        if (req.selfDescriber()   != null) { profile.setSelfDescriber(req.selfDescriber());     changes++; }
        if (req.location()        != null) { profile.setLocation(req.location());               changes++; }
        if (req.academicTitle()   != null) { profile.setAcademicTitle(req.academicTitle());     changes++; }
        if (req.institutionName() != null) { profile.setInstitutionName(req.institutionName()); changes++; }
        if (req.websiteUrl()      != null) { profile.setWebsiteUrl(req.websiteUrl());           changes++; }
        if (req.isForHire()       != null) { profile.setForHire(req.isForHire());               changes++; }
        if (req.isProfileLocked() != null) { profile.setProfileLocked(req.isProfileLocked());   changes++; }

        if (req.madhhabId() != null) {
            Madhhab madhhab = madhhabRepository.findById(req.madhhabId())
                .orElseThrow(() -> new ResourceNotFoundException("Madhhab", "id", req.madhhabId()));
            profile.setMadhhab(madhhab);
            changes++;
        }

        if (req.contentLanguage() != null) {
            try {
                profile.setContentLanguage(Language.valueOf(req.contentLanguage().toUpperCase()));
                changes++;
            } catch (IllegalArgumentException e) {
                throw new BadRequestException(
                        UserMessages.INVALID_LANGUAGE_MSG.formatted(req.contentLanguage()),
                        UserMessages.INVALID_LANGUAGE);
            }
        }

        if (changes > 0) {
            profile.audit(AuditAction.UPDATE, "Profile updated (" + changes + " field(s))");
            profileRepository.save(profile);
            userSearch.indexAsync(myId);
            if (profile.getProfileBio() != null && !profile.getProfileBio().isBlank()) {
                funnelTracker.markProfileCompleted(myId);
            }
            log.info("User [{}] profile updated — {} field(s)", myId, changes);
        }

        return userMapper.toResponse(profile.getUser(), true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  AVATAR
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse uploadAvatar(MultipartFile image) {
        UUID myId = authenticatedUserId();
        validateImage(image);

        UserProfile profile = findProfileOrThrow(myId);
        deleteOldMedia(profile.getAvatarMediaId(), profile.getAvatarS3Key());

        var result = mediaIngest.ingest(image,
                ak.dev.nibras.app.media.enums.MediaSurface.AVATAR, myId, AVATAR_PREFIX + "/" + myId);
        profile.setAvatarUrl(result.url());
        profile.setAvatarS3Key(result.storageKey());
        profile.setAvatarMediaId(result.assetId());
        profile.setAvatarThumbUrl(result.thumbnailUrl());
        profile.audit(AuditAction.UPLOAD, "Avatar uploaded: " + result.storageKey());
        profileRepository.save(profile);
        funnelTracker.markProfileCompleted(myId);

        log.info("User [{}] avatar uploaded — s3Key='{}'", myId, result.storageKey());
        return userMapper.toResponse(profile.getUser(), true);
    }

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public void applyProfileImage(UUID userId, boolean cover, UUID assetId, String url, String thumbnailUrl) {
        UserProfile profile = findProfileOrThrow(userId);
        if (cover) {
            if (assetId != null && assetId.equals(profile.getCoverMediaId())) return;          // already applied
            deleteOldMedia(profile.getCoverMediaId(), profile.getCoverImageS3Key());
            profile.setCoverImageUrl(url);
            profile.setCoverImageS3Key(null);
            profile.setCoverMediaId(assetId);
            profile.audit(AuditAction.UPLOAD, "Cover set from create flow");
        } else {
            if (assetId != null && assetId.equals(profile.getAvatarMediaId())) return;
            deleteOldMedia(profile.getAvatarMediaId(), profile.getAvatarS3Key());
            profile.setAvatarUrl(url);
            profile.setAvatarS3Key(null);
            profile.setAvatarMediaId(assetId);
            profile.setAvatarThumbUrl(thumbnailUrl);
            profile.audit(AuditAction.UPLOAD, "Avatar set from create flow");
        }
        profileRepository.save(profile);
    }

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public void clearProfileImage(UUID userId, boolean cover, UUID assetId) {
        if (assetId == null) return;
        UserProfile profile = findProfileOrThrow(userId);
        if (cover) {
            if (!assetId.equals(profile.getCoverMediaId())) return;
            deleteOldMedia(profile.getCoverMediaId(), profile.getCoverImageS3Key());
            profile.setCoverImageUrl(null);
            profile.setCoverImageS3Key(null);
            profile.setCoverMediaId(null);
            profile.audit(AuditAction.UPDATE, "Cover cleared (create flow job cancelled or not approved)");
        } else {
            if (!assetId.equals(profile.getAvatarMediaId())) return;
            deleteOldMedia(profile.getAvatarMediaId(), profile.getAvatarS3Key());
            profile.setAvatarUrl(null);
            profile.setAvatarS3Key(null);
            profile.setAvatarMediaId(null);
            profile.setAvatarThumbUrl(null);
            profile.audit(AuditAction.UPDATE, "Avatar cleared (create flow job cancelled or not approved)");
        }
        profileRepository.save(profile);
    }

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse removeAvatar() {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);
        deleteOldMedia(profile.getAvatarMediaId(), profile.getAvatarS3Key());
        profile.setAvatarUrl(null);
        profile.setAvatarS3Key(null);
        profile.setAvatarMediaId(null);
        profile.setAvatarThumbUrl(null);
        profile.audit(AuditAction.UPDATE, "Avatar removed");
        profileRepository.save(profile);
        return userMapper.toResponse(profile.getUser(), true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  COVER IMAGE
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse uploadCover(MultipartFile image) {
        UUID myId = authenticatedUserId();
        validateImage(image);

        UserProfile profile = findProfileOrThrow(myId);
        deleteOldMedia(profile.getCoverMediaId(), profile.getCoverImageS3Key());

        var result = mediaIngest.ingest(image,
                ak.dev.nibras.app.media.enums.MediaSurface.PROFILE_COVER, myId, COVER_PREFIX + "/" + myId);
        profile.setCoverImageUrl(result.url());
        profile.setCoverImageS3Key(result.storageKey());
        profile.setCoverMediaId(result.assetId());
        profile.audit(AuditAction.UPLOAD, "Cover uploaded: " + result.storageKey());
        profileRepository.save(profile);

        log.info("User [{}] cover uploaded — s3Key='{}'", myId, result.storageKey());
        return userMapper.toResponse(profile.getUser(), true);
    }

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse removeCover() {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);
        deleteOldMedia(profile.getCoverMediaId(), profile.getCoverImageS3Key());
        profile.setCoverImageUrl(null);
        profile.setCoverImageS3Key(null);
        profile.setCoverMediaId(null);
        profile.audit(AuditAction.UPDATE, "Cover removed");
        profileRepository.save(profile);
        return userMapper.toResponse(profile.getUser(), true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SPECIALIZATIONS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @CacheEvict(value = "user-profile", allEntries = true)
    public UserResponse updateSpecializations(UpdateSpecializationsRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        profile.getSpecializations().clear();

        for (UpdateSpecializationsRequest.SpecializationItem item : req.specializations()) {
            Topic topic = topicRepository.findById(item.topicId())
                .orElseThrow(() -> new ResourceNotFoundException("Topic", "id", item.topicId()));
            UserTopicSpecialization spec =
                    UserTopicSpecialization.of(profile.getId(), topic, item.displayOrder());
            profile.getSpecializations().add(spec);
        }

        profile.audit(AuditAction.UPDATE, "Specializations updated");
        profileRepository.save(profile);
        log.info("User [{}] specializations updated — {} topic(s)", myId, req.specializations().size());

        return userMapper.toResponse(profile.getUser(), true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  HELPERS
    // ══════════════════════════════════════════════════════════════════════════

    private User findActiveOrThrow(UUID id) {
        return userRepository.findActiveById(id)
            .orElseThrow(() -> new ResourceNotFoundException("User", "id", id));
    }

    private UserProfile findProfileOrThrow(UUID userId) {
        return profileRepository.findByUserId(userId)
            .orElseThrow(() -> new ResourceNotFoundException("UserProfile", "userId", userId));
    }

    private UUID authenticatedUserId() {
        return SecurityUtils.getCurrentUserId()
            .orElseThrow(() -> new UnauthorizedException(
                UserMessages.MUST_BE_AUTHENTICATED_MSG));
    }

    private void validateImage(MultipartFile image) {
        if (image == null || image.isEmpty())
            throw new BadRequestException(UserMessages.EMPTY_FILE_MSG, UserMessages.EMPTY_FILE);
        String ct = image.getContentType();
        if (ct == null || !ALLOWED_IMAGE_TYPES.contains(ct.toLowerCase()))
            throw new BadRequestException(UserMessages.INVALID_FILE_TYPE_MSG, UserMessages.INVALID_FILE_TYPE);
        String fn = image.getOriginalFilename();
        if (fn == null || fn.isBlank())
            throw new BadRequestException(UserMessages.MISSING_FILENAME_MSG, UserMessages.MISSING_FILENAME);
        if (fn.contains("..") || fn.contains("/") || fn.contains("\\"))
            throw new BadRequestException(UserMessages.INVALID_FILENAME_MSG, UserMessages.INVALID_FILENAME);
    }

    private void deleteS3Object(String s3Key) {
        if (s3Key == null || s3Key.isBlank()) return;
        try {
            s3.delete(s3Key);
        } catch (Exception e) {
            log.warn("Failed to delete S3 object '{}': {}", s3Key, e.getMessage());
        }
    }

    /** Replace/remove cleanup: pipeline assets delete by id (all renditions), legacy by key. */
    private void deleteOldMedia(UUID mediaId, String s3Key) {
        if (mediaId != null) {
            mediaIngest.deleteAsset(mediaId);
        } else {
            deleteS3Object(s3Key);
        }
    }
}
