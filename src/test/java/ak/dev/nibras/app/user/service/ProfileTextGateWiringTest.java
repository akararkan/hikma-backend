package ak.dev.nibras.app.user.service;

import ak.dev.nibras.app.admin.analytics.FunnelTracker;
import ak.dev.nibras.app.common.exception.ContentRejectedException;
import ak.dev.nibras.app.moderation.text.service.ProfileTextGate;
import ak.dev.nibras.app.user.dto.request.UpdateUserProfileRequest;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.mapper.UserMapper;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.search.service.UserSearchService;
import ak.dev.nibras.app.user.service.impl.PublicProfileReader;
import ak.dev.nibras.app.user.service.impl.UserProfileServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Text moderation v2 where a person edits their profile: with the gate absent (or its surfaces off) the save is exactly today's; with it present every
 * CHANGED text field is checked before any is applied (no half-saved profile), an unchanged field is not checked again, and a limited bio is shown to
 * its owner only.
 */
class ProfileTextGateWiringTest {

    final UserRepository users = mock(UserRepository.class);
    final UserProfileRepository profiles = mock(UserProfileRepository.class);
    final UserSearchService search = mock(UserSearchService.class);
    final FunnelTracker funnel = mock(FunnelTracker.class);
    final UserMapper mapper = new UserMapper();
    final ProfileTextGate gate = mock(ProfileTextGate.class);
    final UserProfileServiceImpl service =
            new UserProfileServiceImpl(users, profiles, null, null, mapper, new PublicProfileReader(users, mapper), null, null, search, funnel);

    final UUID me = UUID.randomUUID();
    UserProfile profile;

    @BeforeEach
    void setUp() {
        User u = User.builder().id(me).username("amina").email("a@example.test").password("x").fname("A").lname("B").role(Role.USER).build();
        profile = UserProfile.builder().userId(me).displayName("Old Name").profileBio("old bio").location("Old City").build();
        u.setProfile(profile);
        profile.setUser(u);
        when(profiles.findByUserId(me)).thenReturn(Optional.of(profile));
        User principal = User.builder().id(me).username("amina").email("a@example.test").password("x").fname("A").lname("B").role(Role.USER).build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private static UpdateUserProfileRequest req(String name, String bio, String location) {
        return new UpdateUserProfileRequest(name, bio, null, location, null, null, null, null, null, null, null);
    }

    @Test
    void withNoGateTheSaveIsExactlyToday() {
        service.updateMyProfile(req("New Name", "new bio", null));
        assertThat(profile.getDisplayName()).isEqualTo("New Name");
        assertThat(profile.getProfileBio()).isEqualTo("new bio");
        assertThat(profile.getBioLimited()).as("untouched").isNull();
        verify(profiles).save(profile);
    }

    @Test
    void aRefusedFieldLeavesEveryOtherFieldUnsavedAndUnapplied() {
        service.setTextGate(gate);
        when(gate.check(eq(me), eq("bio"), eq("location"), anyString())).thenThrow(new ContentRejectedException("no", "CONTENT_REJECTED", "mod.block", UUID.randomUUID(), true));
        assertThatThrownBy(() -> service.updateMyProfile(req("New Name", "new bio", "Bad City"))).isInstanceOf(ContentRejectedException.class);
        assertThat(profile.getDisplayName()).as("not applied").isEqualTo("Old Name");
        assertThat(profile.getProfileBio()).isEqualTo("old bio");
        assertThat(profile.getLocation()).isEqualTo("Old City");
        verify(profiles, never()).save(any());
    }

    @Test
    void anUnchangedFieldIsNotCheckedAgain() {
        service.setTextGate(gate);
        service.updateMyProfile(req("Old Name", "old bio", "Old City"));
        verify(gate, never()).check(any(), anyString(), anyString(), anyString());
    }

    @Test
    void aLimitedBioIsSavedFlaggedShownToItsOwnerAndHiddenFromEveryoneElse() {
        service.setTextGate(gate);
        when(gate.check(me, "bio", "bio", "borderline bio")).thenReturn(ProfileTextGate.Verdict.LIMITED);
        UserResponse own = service.updateMyProfile(req(null, "borderline bio", null));
        assertThat(profile.getBioLimited()).isTrue();
        verify(profiles).save(profile);
        assertThat(own.profile().profileBio()).isEqualTo("borderline bio");
        assertThat(own.profile().bioLimited()).isTrue();
        UserResponse stranger = mapper.toPublicBase(profile.getUser());
        assertThat(stranger.profile().profileBio()).as("a limited bio is the owner's only").isNull();
        assertThat(stranger.profile().bioLimited()).isNull();
    }

    @Test
    void aCleanReplacementClearsTheFlag() {
        service.setTextGate(gate);
        profile.setBioLimited(Boolean.TRUE);
        when(gate.check(me, "bio", "bio", "a fine bio")).thenReturn(ProfileTextGate.Verdict.CLEAN);
        service.updateMyProfile(req(null, "a fine bio", null));
        assertThat(profile.getBioLimited()).isFalse();
        assertThat(mapper.toPublicBase(profile.getUser()).profile().profileBio()).isEqualTo("a fine bio");
    }

    @Test
    void anOldClientsProfileJsonHasNoBioLimitedKeyWhenNothingIsLimited() throws Exception {
        UserResponse r = mapper.toResponse(profile.getUser(), true);
        com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper()
                .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL).findAndRegisterModules();
        assertThat(om.writeValueAsString(r)).doesNotContain("bioLimited");
    }
}
