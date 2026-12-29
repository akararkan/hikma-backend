package ak.dev.nibras.app.user.service.impl;

import ak.dev.nibras.app.common.enums.AuditAction;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.DuplicateResourceException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.common.messages.UserMessages;
import ak.dev.nibras.app.security.ProfileViewer;
import ak.dev.nibras.app.security.SecurityUtils;
import ak.dev.nibras.app.user.dto.request.AddContactRequest;
import ak.dev.nibras.app.user.dto.request.AddLinkRequest;
import ak.dev.nibras.app.user.dto.request.EditContactRequest;
import ak.dev.nibras.app.user.dto.request.EditLinkRequest;
import ak.dev.nibras.app.user.dto.request.UpdateProfileRequest;
import ak.dev.nibras.app.user.dto.response.UserContactResponse;
import ak.dev.nibras.app.user.dto.response.UserLinkResponse;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserContact;
import ak.dev.nibras.app.user.entity.UserLink;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.repository.RefreshTokenRepository;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class UserServiceImpl implements UserService {

    private final UserRepository         userRepository;
    private final UserProfileRepository  profileRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    /** CH1: ends live locations / removes chat files on account events (its own dependencies are lazy). */
    private final ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle chatMediaLifecycle;
    private final org.springframework.context.ApplicationEventPublisher erasureEvents;
    private final UserMapper             userMapper;

    /** Reels viewer spec §3.2: handle-change rate limit, reservation and look-alike check (optional bean). */
    private ak.dev.nibras.app.feed.reels.viewer.HandleGuard handleGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setHandleGuard(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.feed.reels.viewer.HandleGuard g) {
        this.handleGuard = g;
    }
    /** Text moderation v2 (optional): checks names and link labels BEFORE anything is saved. Absent or mode off = nothing changes. */
    private ak.dev.nibras.app.moderation.text.service.ProfileTextGate textGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTextGate(@org.springframework.context.annotation.Lazy ak.dev.nibras.app.moderation.text.service.ProfileTextGate g) {
        this.textGate = g;
    }
    private final ak.dev.nibras.app.user.search.service.UserSearchService userSearch;

    // ══════════════════════════════════════════════════════════════════════════
    //  PROFILE READ
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    @Transactional(readOnly = true)
    public UserResponse getProfile(UUID userId) {
        User user = findActiveOrThrow(userId);
        return viewable(user, "id", userId);
    }

    /**
     * By handle only. This used to fall back to an e-mail lookup when the identifier contained '@', which let an
     * anonymous caller test whether an address is registered (and read it back); a handle can never contain '@'
     * (USER_API §8.1), so such an identifier is simply not a user. The exact-address lookup is {@link #getProfileByEmail}.
     */
    @Override
    @Transactional(readOnly = true)
    public UserResponse getProfileByUsername(String identifier) {
        User user = identifier == null || identifier.contains("@") ? null
            : userRepository.findByUsernameAndDeletedAtIsNull(identifier).orElse(null);
        if (user == null) throw new ResourceNotFoundException("User", "username", identifier);
        return viewable(user, "username", identifier);
    }

    /** Callers must be signed in and rate limited (UserController); the answer is the same view any stranger gets. */
    @Override
    @Transactional(readOnly = true)
    public UserResponse getProfileByEmail(String email) {
        User user = userRepository.findByEmailAndDeletedAtIsNull(email)
            .orElseThrow(() -> new ResourceNotFoundException("User", "email", "?"));
        return viewable(user, "email", "?");
    }

    /**
     * What the current request's viewer may see of {@code user}: a suspended account is invisible (the same 404 as a
     * missing one) to everyone except the account holder and ADMIN; everyone else gets the viewer-specific mapping
     * (no e-mail/role for strangers, a private account's locked header for non-followers).
     */
    private UserResponse viewable(User user, String field, Object key) {
        ProfileViewer viewer = ProfileViewer.current();
        if (user.isSuspended() && !viewer.seesPrivateFieldsOf(user.getId())) {
            throw new ResourceNotFoundException("User", field, key);
        }
        return userMapper.toResponse(user, viewer);
    }

    @Override
    @Transactional(readOnly = true)
    public UserResponse getMyProfile() {
        UUID myId = authenticatedUserId();
        User user = findActiveOrThrow(myId);
        return userMapper.toResponse(user, true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  AUTH-LAYER IDENTITY UPDATE (fname, lname, username)
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public UserResponse updateProfile(UpdateProfileRequest req) {
        UUID myId = authenticatedUserId();
        User user = findActiveOrThrow(myId);

        // Text moderation v2: every changed name is checked BEFORE any is applied, so a refusal never half-saves (no-op while the surfaces are off).
        if (textGate != null) {
            if (req.fname() != null && !req.fname().equals(user.getFname())) textGate.check(myId, "display_name", "fname", req.fname());
            if (req.lname() != null && !req.lname().equals(user.getLname())) textGate.check(myId, "display_name", "lname", req.lname());
            if (req.username() != null && !req.username().equalsIgnoreCase(user.getUsername())) textGate.check(myId, "username", "username", req.username());
        }

        int changes = 0;
        if (req.fname() != null) { user.setFname(req.fname()); changes++; }
        if (req.lname() != null) { user.setLname(req.lname()); changes++; }

        if (req.username() != null && !req.username().equalsIgnoreCase(user.getUsername())) {
            if (userRepository.existsByUsernameAndDeletedAtIsNull(req.username())) {
                throw new DuplicateResourceException("User", "username", req.username());
            }
            String previousHandle = user.getUsername();
            if (handleGuard != null) handleGuard.checkChange(myId, previousHandle, req.username());
            user.setUsername(req.username());
            if (handleGuard != null) handleGuard.recordChange(myId, previousHandle, req.username());
            changes++;
        }

        if (changes > 0) {
            user.audit(AuditAction.UPDATE, "Identity updated (" + changes + " field(s))");
            userRepository.save(user);
            userSearch.indexAsync(myId);
        }

        return userMapper.toResponse(user, true);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  LINKS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public UserLinkResponse addLink(AddLinkRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        if (textGate != null) textGate.check(myId, "bio", "link_label", req.description());

        boolean urlExists = profile.getLinks().stream()
            .anyMatch(l -> l.getUrl().equalsIgnoreCase(req.url()));
        if (urlExists) throw new DuplicateResourceException("Link", "url", req.url());

        UserLink link = UserLink.builder()
            .profileId(profile.getId())
            .platform(req.platform())
            .description(req.description())
            .url(req.url())
            .isPublic(req.isPublic())
            .displayOrder(req.displayOrder())
            .build();
        link.audit(AuditAction.CREATE, "Link added: " + req.platform().getDisplayName());

        profile.getLinks().add(link);
        profileRepository.save(profile);

        log.info("User [{}] link added — platform={}", myId, req.platform());
        return userMapper.toLinkResponse(link);
    }

    @Override
    public UserLinkResponse editLink(UUID linkId, EditLinkRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        UserLink link = profile.getLinks().stream()
            .filter(l -> l.getId().equals(linkId))
            .findFirst()
            .orElseThrow(() -> new ResourceNotFoundException("Link", "id", linkId));

        if (req.platform() != null)     link.setPlatform(req.platform());
        if (req.description() != null)  {
            if (textGate != null && !req.description().equals(link.getDescription())) textGate.check(authenticatedUserId(), "bio", "link_label", req.description());
            link.setDescription(req.description());
        }
        if (req.url() != null)          link.setUrl(req.url());
        if (req.isPublic() != null)     link.setPublic(req.isPublic());
        if (req.displayOrder() != null) link.setDisplayOrder(req.displayOrder());

        link.audit(AuditAction.UPDATE, "Link updated");
        profileRepository.save(profile);
        return userMapper.toLinkResponse(link);
    }

    @Override
    public void removeLink(UUID linkId) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);
        boolean removed = profile.getLinks().removeIf(l -> l.getId().equals(linkId));
        if (!removed) throw new ResourceNotFoundException("Link", "id", linkId);
        profileRepository.save(profile);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  CONTACTS
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public UserContactResponse addContact(AddContactRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        boolean duplicate = profile.getContacts().stream()
            .anyMatch(c -> c.getPlatform() == req.platform()
                        && c.getValue().equalsIgnoreCase(req.value()));
        if (duplicate) throw new DuplicateResourceException("Contact", "platform+value",
            req.platform() + ":" + req.value());

        UserContact contact = UserContact.builder()
            .profileId(profile.getId())
            .platform(req.platform())
            .value(req.value())
            .isPublic(req.isPublic())
            .build();
        contact.audit(AuditAction.CREATE, "Contact added: " + req.platform().getDisplayName());

        profile.getContacts().add(contact);
        profileRepository.save(profile);

        log.info("User [{}] contact added — platform={}", myId, req.platform());
        return userMapper.toContactResponse(contact);
    }

    @Override
    public UserContactResponse editContact(UUID contactId, EditContactRequest req) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);

        UserContact contact = profile.getContacts().stream()
            .filter(c -> c.getId().equals(contactId))
            .findFirst()
            .orElseThrow(() -> new ResourceNotFoundException("Contact", "id", contactId));

        if (req.platform() != null) contact.setPlatform(req.platform());
        if (req.value() != null)    contact.setValue(req.value());
        if (req.isPublic() != null) contact.setPublic(req.isPublic());

        contact.audit(AuditAction.UPDATE, "Contact updated");
        profileRepository.save(profile);
        return userMapper.toContactResponse(contact);
    }

    @Override
    public void removeContact(UUID contactId) {
        UUID myId = authenticatedUserId();
        UserProfile profile = findProfileOrThrow(myId);
        boolean removed = profile.getContacts().removeIf(c -> c.getId().equals(contactId));
        if (!removed) throw new ResourceNotFoundException("Contact", "id", contactId);
        profileRepository.save(profile);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  SEARCH
    // ══════════════════════════════════════════════════════════════════════════

    /**
     * Hard cap on how many ranked ids a text search will pull. Search UIs
     * never page this deep; the cap bounds the IN-clause batch load and the
     * response-time worst case no matter what page/size the client sends.
     */
    private static final int MAX_SEARCH_RESULTS = 200;

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponse> searchUsers(String query, Pageable pageable) {
        if (query == null || query.isBlank()) {
            ProfileViewer viewer = ProfileViewer.current();
            Page<User> all = userRepository.findAllActive(pageable);
            java.util.List<User> shown = all.getContent().stream().filter(u -> searchable(u, viewer)).toList();
            Map<UUID, UserResponse> mapped = userMapper.toResponses(shown, viewer);
            return new org.springframework.data.domain.PageImpl<>(
                    shown.stream().map(u -> mapped.get(u.getId())).toList(), pageable, all.getTotalElements());
        }
        ProfileViewer viewer = ProfileViewer.current();
        return pageRanked(searchRanked(query.trim(), fetchLimit(pageable)), pageable, u -> searchable(u, viewer), viewer);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<UserResponse> searchEligibleContributors(String query, Pageable pageable) {
        // Any member can be a contributor (there are no researcher / scholar account types).
        return searchUsers(query, pageable);
    }

    /**
     * Ranked id search riding the GIN indexes instead of a sequential-scan
     * {@code LIKE '%q%'}: full-text first, trigram fuzzy as fallback, and the
     * prefix matcher for queries too short to form trigrams. Emails are
     * deliberately NOT searchable here — use the dedicated email lookup.
     */
    private java.util.List<User> searchRanked(String q, int fetchLimit) {
        java.util.List<Object[]> hits = q.length() < 3
            ? userRepository.findMentionCandidates(q, fetchLimit)
            : userRepository.searchUsersFts(q, fetchLimit);
        if (hits.isEmpty() && q.length() >= 3) {
            hits = userRepository.searchUsersTrgm(q, fetchLimit);
        }
        if (hits.isEmpty()) return java.util.List.of();

        java.util.List<UUID> ids = hits.stream().map(r -> (UUID) r[0]).toList();
        // Profile join-fetched: the response mapper reads displayName/avatar,
        // which would otherwise lazy-load one profile per hit.
        java.util.Map<UUID, User> byId = userRepository.findActiveWithProfileByIdIn(ids).stream()
            .collect(java.util.stream.Collectors.toMap(User::getId, u -> u));
        // Re-apply the ranking order lost by the batch load.
        return ids.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
    }

    /** A suspended account is not findable by anyone but ADMIN (and itself). */
    private static boolean searchable(User u, ProfileViewer viewer) {
        return !u.isSuspended() || viewer.seesPrivateFieldsOf(u.getId());
    }

    private Page<UserResponse> pageRanked(java.util.List<User> ranked, Pageable pageable,
                                          java.util.function.Predicate<User> filter, ProfileViewer viewer) {
        java.util.List<User> filtered = ranked.stream().filter(filter).toList();
        java.util.List<User> pageUsers = filtered.stream().skip(pageable.getOffset()).limit(pageable.getPageSize()).toList();
        Map<UUID, UserResponse> mapped = userMapper.toResponses(pageUsers, viewer);
        java.util.List<UserResponse> slice = pageUsers.stream().map(u -> mapped.get(u.getId())).toList();
        return new org.springframework.data.domain.PageImpl<>(slice, pageable, filtered.size());
    }

    private int fetchLimit(Pageable pageable) {
        return (int) Math.min(pageable.getOffset() + pageable.getPageSize(), MAX_SEARCH_RESULTS);
    }

    // ══════════════════════════════════════════════════════════════════════════
    //  ACCOUNT DELETION
    // ══════════════════════════════════════════════════════════════════════════

    @Override
    public void deleteMyAccount() {
        UUID myId = authenticatedUserId();
        log.warn("User [{}] requesting account deletion", myId);

        User user = findActiveOrThrow(myId);

        // Clean up R2 avatar from profile before soft-delete
        UserProfile profile = user.getProfile();
        if (profile != null && profile.getAvatarS3Key() != null) {
            log.info("Profile avatar cleanup for deleted user [{}]", myId);
        }

        refreshTokenRepository.revokeAllForUser(myId);
        chatMediaLifecycle.onAccountDeleted(myId);   // CH1: live shares end, chat files and voice messages are removed
        user.audit(AuditAction.DELETE, "Account soft-deleted by user");
        userRepository.save(user);
        userRepository.softDelete(user.getId());
        userSearch.deleteAsync(myId);
        // Immediate self-delete has no grace period: deactivate AND erase the newer stores (tracked, retried; after commit).
        erasureEvents.publishEvent(new ak.dev.nibras.app.settings.data.erasure.AccountErasure.Requested(myId,
                java.util.Set.of(ak.dev.nibras.app.settings.data.erasure.AccountErasure.Phase.DEACTIVATE,
                        ak.dev.nibras.app.settings.data.erasure.AccountErasure.Phase.ERASE), "self-delete"));

        log.warn("User [{}] ({}) account soft-deleted", myId, user.getEmail());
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

    private void validateProfileImage(org.springframework.web.multipart.MultipartFile image) {
        if (image == null || image.isEmpty())
            throw new BadRequestException(UserMessages.EMPTY_FILE_PROFILE_MSG, UserMessages.EMPTY_FILE);
        String ct = image.getContentType();
        if (ct == null || !java.util.Arrays.asList(
                "image/jpeg", "image/png", "image/webp", "image/gif").contains(ct.toLowerCase()))
            throw new BadRequestException(UserMessages.INVALID_FILE_TYPE_MSG, UserMessages.INVALID_FILE_TYPE);
        String fn = image.getOriginalFilename();
        if (fn == null || fn.isBlank())
            throw new BadRequestException(UserMessages.MISSING_FILENAME_MSG, UserMessages.MISSING_FILENAME);
        if (fn.contains("..") || fn.contains("/") || fn.contains("\\"))
            throw new BadRequestException(UserMessages.INVALID_FILENAME_MSG, UserMessages.INVALID_FILENAME);
    }
}
