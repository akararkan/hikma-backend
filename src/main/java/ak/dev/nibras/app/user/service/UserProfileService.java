package ak.dev.nibras.app.user.service;

import ak.dev.nibras.app.user.dto.request.UpdateSpecializationsRequest;
import ak.dev.nibras.app.user.dto.request.UpdateUserProfileRequest;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import org.springframework.web.multipart.MultipartFile;

import java.util.UUID;

public interface UserProfileService {

    UserResponse getPublicProfile(UUID userId);

    /**
     * Create flow (docs/create/CREATE_FLOW.md): sets the avatar or cover from an image that was uploaded beforehand through
     * the media pipeline, replacing (and deleting) the old one. Idempotent for the same asset.
     */
    void applyProfileImage(UUID userId, boolean cover, UUID assetId, String url, String thumbnailUrl);

    /**
     * Create flow: undoes {@link #applyProfileImage} when its job is cancelled or its image is refused by moderation. Only acts
     * while the profile STILL points at that asset, so a later, unrelated change of avatar is never undone. Idempotent.
     */
    void clearProfileImage(UUID userId, boolean cover, UUID assetId);

    UserResponse getMyProfile();

    UserResponse updateMyProfile(UpdateUserProfileRequest request);

    UserResponse uploadAvatar(MultipartFile image);

    UserResponse removeAvatar();

    UserResponse uploadCover(MultipartFile image);

    UserResponse removeCover();

    UserResponse updateSpecializations(UpdateSpecializationsRequest request);
}
