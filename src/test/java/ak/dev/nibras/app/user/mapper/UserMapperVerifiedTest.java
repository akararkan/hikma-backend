package ak.dev.nibras.app.user.mapper;

import ak.dev.nibras.app.post.dto.AuthorSummary;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.BadgeType;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.service.VerifiedLookup;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The clients read the check mark only from the server: {@code verified} + a VERIFIED badge, never from the role. */
class UserMapperVerifiedTest {

    private static User user(Role role) {
        return User.builder().id(UUID.randomUUID()).username("u").email("u@x.test").password("x").fname("A").lname("B").role(role).build();
    }

    @Test void verifiedMemberGetsTheFlagAndOneBadge_regardlessOfRole() {
        VerifiedLookup lookup = mock(VerifiedLookup.class);
        UserMapper mapper = new UserMapper();
        mapper.setVerifiedLookup(lookup);
        for (Role role : Role.values()) {
            User u = user(role);
            when(lookup.isVerified(u.getId())).thenReturn(true);
            UserResponse r = mapper.toResponse(u);
            assertThat(r.verified()).isTrue();
            assertThat(r.badges()).extracting(b -> b.type()).containsExactly(BadgeType.VERIFIED);
        }
    }

    @Test void unverifiedMemberHasNoBadgeAndFlagFalse_evenAnAdmin() {
        VerifiedLookup lookup = mock(VerifiedLookup.class);
        UserMapper mapper = new UserMapper();
        mapper.setVerifiedLookup(lookup);
        User admin = user(Role.ADMIN);
        UserResponse r = mapper.toResponse(admin);
        assertThat(r.verified()).isFalse();
        assertThat(r.badges()).isEmpty();
    }

    @Test void listMappingAsksOnceForTheWholeList() {
        VerifiedLookup lookup = mock(VerifiedLookup.class);
        UserMapper mapper = new UserMapper();
        mapper.setVerifiedLookup(lookup);
        User a = user(Role.USER), b = user(Role.USER);
        when(lookup.verifiedAmong(any())).thenReturn(Set.of(a.getId()));
        var out = mapper.toResponses(List.of(a, b));
        assertThat(out.get(a.getId()).verified()).isTrue();
        assertThat(out.get(b.getId()).verified()).isFalse();
        org.mockito.Mockito.verify(lookup, org.mockito.Mockito.times(1)).verifiedAmong(any());
    }

    @Test void withoutALookupTheFlagReadsFalse() {
        assertThat(new UserMapper().toResponse(user(Role.USER)).verified()).isFalse();
    }

    @Test void authorSummaryCarriesTheFlagAndTheOldConstructorMeansNotVerified() {
        UUID id = UUID.randomUUID();
        assertThat(new AuthorSummary(id, "u", "U", null, true).verified()).isTrue();
        assertThat(new AuthorSummary(id, "u", "U", null).verified()).isFalse();
    }
}
