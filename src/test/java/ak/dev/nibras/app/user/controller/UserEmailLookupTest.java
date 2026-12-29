package ak.dev.nibras.app.user.controller;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.user.dto.response.UserResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.service.UserService;
import ak.dev.nibras.app.user.service.UserStatsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code GET /users/email/{email}} tells whether an address is registered: signed-in callers only, rate limited per member. */
class UserEmailLookupTest {

    final UserService users = mock(UserService.class);
    final RateLimiter limiter = mock(RateLimiter.class);
    final UserController c = new UserController(users, mock(UserStatsService.class), limiter);
    final UUID me = UUID.randomUUID();

    @BeforeEach @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void theRouteDeclaresAuthenticationAndNoAnonymousCallerReachesTheLookup() throws Exception {
        PreAuthorize pre = UserController.class.getMethod("getByEmail", String.class).getAnnotation(PreAuthorize.class);
        assertThat(pre).as("GET /users/email/{email} must carry @PreAuthorize").isNotNull();
        assertThat(pre.value()).isEqualTo("isAuthenticated()");

        // belt and braces: even when the annotation is bypassed (no principal) the handler itself answers 401
        assertThatThrownBy(() -> c.getByEmail("a@example.test")).isInstanceOf(UnauthorizedException.class);
        verify(users, never()).getProfileByEmail(any());
        verify(limiter, never()).check(any(), any(), anyInt(), any());
    }

    @Test void aSignedInMemberIsRateLimitedPerUserThenServed() {
        User principal = User.builder().id(me).username("m").email("m@example.test").password("x").fname("M").lname("N").role(Role.USER).build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        UserResponse found = mock(UserResponse.class);
        when(users.getProfileByEmail("a@example.test")).thenReturn(found);

        assertThat(c.getByEmail("a@example.test").getBody()).isSameAs(found);
        verify(limiter).check(eq("user-email-lookup"), eq(me), eq(UserController.EMAIL_LOOKUPS_PER_MINUTE), eq(Duration.ofMinutes(1)));
    }

    @Test void overTheLimitTheLookupIsNeverReached() {
        User principal = User.builder().id(me).username("m").email("m@example.test").password("x").fname("M").lname("N").role(Role.USER).build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
        doThrow(new RateLimitExceededException("user-email-lookup", 30L)).when(limiter).check(any(), any(), anyInt(), any());
        assertThatThrownBy(() -> c.getByEmail("a@example.test")).isInstanceOf(RateLimitExceededException.class);
        verify(users, never()).getProfileByEmail(any());
    }
}
