package ak.dev.nibras.app.user.service;

import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserLink;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.enums.LinkPlatform;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.impl.PublicProfileReader;
import ak.dev.nibras.app.user.service.impl.UserProfileServiceImpl;
import ak.dev.nibras.app.user.service.impl.UserServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The profile reads that need no token: who gets which view of which account (no database; repositories are mocks).
 * Covers the anonymous / other member / self / ADMIN matrix for suspended and private accounts.
 */
class ProfileReadVisibilityTest {

    static final String SECRET_EMAIL = "someone.private@example.test";

    final UserRepository users = mock(UserRepository.class);
    final UserMapper mapper = new UserMapper();
    final PublicProfileReader reader = new PublicProfileReader(users, mapper);
    final UserServiceImpl userService = new UserServiceImpl(users, null, null, null, null, mapper, null);
    final UserProfileServiceImpl profileService =
            new UserProfileServiceImpl(users, null, null, null, mapper, reader, null, null, null, null);

    final UUID targetId = UUID.randomUUID(), meId = UUID.randomUUID(), adminId = UUID.randomUUID(), followerId = UUID.randomUUID();

    @BeforeEach void clear() { SecurityContextHolder.clearContext(); }
    @AfterEach void after() { SecurityContextHolder.clearContext(); }

    User account(UUID id, String handle, Role role, LocalDateTime suspendedUntil) {
        User u = User.builder().id(id).username(handle).email(SECRET_EMAIL).password("x").fname("A").lname("B").role(role)
                .suspendedUntil(suspendedUntil).emailVerifiedAt(LocalDateTime.now()).build();
        UserProfile p = UserProfile.builder().displayName("Name " + handle).profileBio("bio").build();
        p.getLinks().add(UserLink.builder().platform(LinkPlatform.values()[0]).url("https://l.example.test").build());
        u.setProfile(p);
        return u;
    }

    void signIn(UUID id, Role role) {
        User principal = User.builder().id(id).username("viewer").email("v@example.test").password("x").fname("V").lname("W").role(role).build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    User target(UUID id, LocalDateTime suspendedUntil) {
        User t = account(id, "target", Role.USER, suspendedUntil);
        when(users.findActiveById(id)).thenReturn(Optional.of(t));
        when(users.findByUsernameAndDeletedAtIsNull("target")).thenReturn(Optional.of(t));
        when(users.findByEmailAndDeletedAtIsNull(SECRET_EMAIL)).thenReturn(Optional.of(t));
        return t;
    }

    PrivateAccounts privateTarget() {
        return new PrivateAccounts() {
            public boolean isPrivate(UUID id) { return targetId.equals(id); }
            public Set<UUID> privateAmong(Collection<UUID> ids) { return ids.contains(targetId) ? Set.of(targetId) : Set.of(); }
            public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) {
                return owners.contains(targetId) && !targetId.equals(viewer) && !followerId.equals(viewer) ? Set.of(targetId) : Set.of();
            }
        };
    }

    // ── no e-mail / role for strangers, on every public profile read ──────────

    @Test void everyPublicReadHidesAccountFieldsFromAnonymousCallers() {
        target(targetId, null);
        for (UserResponse r : List.of(userService.getProfile(targetId), userService.getProfileByUsername("target"),
                profileService.getPublicProfile(targetId), userService.getProfileByEmail(SECRET_EMAIL))) {
            assertThat(r.email()).isNull();
            assertThat(r.role()).isNull();
            assertThat(r.isEmailVerified()).isNull();
            assertThat(r.username()).isEqualTo("target");
        }
    }

    @Test void theAccountHolderAndAnAdminGetAFreshFullViewOfProfileReads() {
        target(targetId, null);
        signIn(targetId, Role.USER);
        assertThat(userService.getProfile(targetId).email()).isEqualTo(SECRET_EMAIL);
        assertThat(profileService.getPublicProfile(targetId).email()).isEqualTo(SECRET_EMAIL);
        signIn(adminId, Role.ADMIN);
        assertThat(userService.getProfileByUsername("target").email()).isEqualTo(SECRET_EMAIL);
        assertThat(profileService.getPublicProfile(targetId).role()).isEqualTo(Role.USER);
        signIn(meId, Role.USER);
        assertThat(profileService.getPublicProfile(targetId).email()).isNull();
    }

    @Test void theUsernameRouteNoLongerResolvesAnEmailAddress() {
        target(targetId, null);
        assertThatThrownBy(() -> userService.getProfileByUsername(SECRET_EMAIL)).isInstanceOf(ResourceNotFoundException.class);
        verify(users, never()).findByEmailAndDeletedAtIsNull(anyString());
    }

    // ── suspended accounts ───────────────────────────────────────────────────

    @Test void aSuspendedAccountIsA404ForAnonymousAndOtherMembersOnEveryRoute() {
        target(targetId, LocalDateTime.now().plusDays(3));
        for (Runnable none : List.<Runnable>of(() -> {}, () -> signIn(meId, Role.USER))) {
            none.run();
            assertThatThrownBy(() -> userService.getProfile(targetId)).isInstanceOf(ResourceNotFoundException.class);
            assertThatThrownBy(() -> userService.getProfileByUsername("target")).isInstanceOf(ResourceNotFoundException.class);
            assertThatThrownBy(() -> userService.getProfileByEmail(SECRET_EMAIL)).isInstanceOf(ResourceNotFoundException.class);
            assertThatThrownBy(() -> profileService.getPublicProfile(targetId)).isInstanceOf(ResourceNotFoundException.class);
        }
    }

    @Test void aSuspendedAccountStaysVisibleToAnAdminAndToItself() {
        target(targetId, LocalDateTime.now().plusDays(3));
        signIn(adminId, Role.ADMIN);
        assertThat(userService.getProfile(targetId).status()).isEqualTo("SUSPENDED");
        assertThat(profileService.getPublicProfile(targetId).status()).isEqualTo("SUSPENDED");
        signIn(targetId, Role.USER);
        assertThat(userService.getProfile(targetId).id()).isEqualTo(targetId);
    }

    @Test void aSuspensionThatEndedIsNotHidden() {
        target(targetId, LocalDateTime.now().minusDays(1));
        assertThat(userService.getProfile(targetId).status()).isEqualTo("ACTIVE");
    }

    @Test void theSuspendedNotFoundIsTheSameAnswerAsAMissingUser() {
        target(targetId, LocalDateTime.now().plusDays(3));
        UUID missing = UUID.randomUUID();
        when(users.findActiveById(missing)).thenReturn(Optional.empty());
        Throwable suspended = org.assertj.core.api.Assertions.catchThrowable(() -> userService.getProfile(targetId));
        Throwable gone = org.assertj.core.api.Assertions.catchThrowable(() -> userService.getProfile(missing));
        assertThat(suspended).isInstanceOf(ResourceNotFoundException.class);
        assertThat(gone).isInstanceOf(ResourceNotFoundException.class);
        assertThat(((ResourceNotFoundException) suspended).getStatus()).isEqualTo(((ResourceNotFoundException) gone).getStatus());
    }

    // ── private accounts ─────────────────────────────────────────────────────

    @Test void aPrivateAccountGivesAnonymousAndNonFollowersOnlyTheLockedHeader() {
        mapper.setPrivateAccounts(privateTarget());
        target(targetId, null);
        UserResponse anon = profileService.getPublicProfile(targetId);
        assertThat(anon.profile().accountPrivate()).isTrue();
        assertThat(anon.profile().displayName()).isEqualTo("Name target");
        assertThat(anon.profile().links()).isEmpty();
        assertThat(userService.getProfile(targetId).profile().links()).isEmpty();
        signIn(meId, Role.USER);
        assertThat(profileService.getPublicProfile(targetId).profile().links()).isEmpty();
    }

    @Test void followerOwnerAndAdminKeepTheFullPrivateProfile() {
        mapper.setPrivateAccounts(privateTarget());
        target(targetId, null);
        signIn(followerId, Role.USER);
        assertThat(profileService.getPublicProfile(targetId).profile().links()).hasSize(1);
        assertThat(userService.getProfile(targetId).profile().links()).hasSize(1);
        signIn(targetId, Role.USER);
        assertThat(profileService.getPublicProfile(targetId).profile().links()).hasSize(1);
        signIn(adminId, Role.ADMIN);
        assertThat(profileService.getPublicProfile(targetId).profile().links()).hasSize(1);
    }

    // ── search ───────────────────────────────────────────────────────────────

    @Test void directoryListingHidesSuspendedAccountsAndEmailsFromAnonymousCallers() {
        User ok = account(UUID.randomUUID(), "ok", Role.USER, null);
        User gone = account(UUID.randomUUID(), "gone", Role.USER, LocalDateTime.now().plusDays(1));
        when(users.findAllActive(any())).thenReturn(new PageImpl<>(List.of(ok, gone), PageRequest.of(0, 20), 2));
        var page = userService.searchUsers("", PageRequest.of(0, 20));
        assertThat(page.getContent()).extracting(UserResponse::username).containsExactly("ok");
        assertThat(page.getContent()).allSatisfy(r -> { assertThat(r.email()).isNull(); assertThat(r.role()).isNull(); });
    }

    @Test void textSearchHidesSuspendedAccountsAndEmailsFromAnonymousCallers() {
        User ok = account(UUID.randomUUID(), "okay", Role.USER, null);
        User gone = account(UUID.randomUUID(), "goner", Role.USER, LocalDateTime.now().plusDays(1));
        when(users.findMentionCandidates(anyString(), anyInt())).thenReturn(List.<Object[]>of(new Object[]{ok.getId()}, new Object[]{gone.getId()}));
        when(users.findActiveWithProfileByIdIn(any())).thenReturn(List.of(ok, gone));
        var page = userService.searchUsers("ok", PageRequest.of(0, 20));
        assertThat(page.getContent()).extracting(UserResponse::username).containsExactly("okay");
        assertThat(page.getContent().get(0).email()).isNull();
        signIn(adminId, Role.ADMIN);
        assertThat(userService.searchUsers("ok", PageRequest.of(0, 20)).getContent()).hasSize(2);
        assertThat(userService.searchUsers("ok", PageRequest.of(0, 20)).getContent().get(0).email()).isEqualTo(SECRET_EMAIL);
    }
}
