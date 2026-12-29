package ak.dev.nibras.app.settings.safety.sanction;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostingRestrictionGuardTest {

    private final PostingRestrictionGuard guard = new PostingRestrictionGuard();
    private final String id = UUID.randomUUID().toString();

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void publishingRoutesAreCovered() {
        assertThat(guard.isPublishing("POST", "/api/v1/posts")).isTrue();
        assertThat(guard.isPublishing("POST", "/api/v1/posts/" + id + "/comments")).isTrue();
        assertThat(guard.isPublishing("POST", "/api/v1/conversations/" + id + "/messages")).isTrue();
        assertThat(guard.isPublishing("POST", "/api/v1/questions/" + id + "/answers/" + id + "/replies")).isTrue();
        assertThat(guard.isPublishing("PATCH", "/api/v1/researches/" + id)).isTrue();
        assertThat(guard.isPublishing("POST", "/api/v1/topics/proposals")).isTrue();
    }

    @Test
    void readingAndReactingAreNot() {
        assertThat(guard.isPublishing("GET", "/api/v1/posts")).isFalse();
        assertThat(guard.isPublishing("POST", "/api/v1/posts/" + id + "/reactions")).isFalse();
        assertThat(guard.isPublishing("POST", "/api/v1/posts/" + id + "/saves")).isFalse();
        assertThat(guard.isPublishing("POST", "/api/v1/questions/" + id + "/answers/" + id + "/react")).isFalse();
        assertThat(guard.isPublishing("POST", "/api/v1/users/" + id + "/follow")).isFalse();
        assertThat(guard.isPublishing("POST", "/api/v1/conversations/" + id + "/read")).isFalse();
    }

    @Test
    void refusesARestrictedMemberAndLetsOthersThrough() {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/posts");
        User member = User.builder().id(UUID.randomUUID()).build();
        signIn(member);
        assertThat(guard.preHandle(req, new MockHttpServletResponse(), new Object())).isTrue();

        member.setPostingRestrictedUntil(LocalDateTime.now().plusHours(2));
        assertThatThrownBy(() -> guard.preHandle(req, new MockHttpServletResponse(), new Object()))
                .isInstanceOf(ForbiddenException.class);

        member.setPostingRestrictedUntil(LocalDateTime.now().minusMinutes(1));   // over
        assertThat(guard.preHandle(req, new MockHttpServletResponse(), new Object())).isTrue();

        member.setSuspendedUntil(LocalDateTime.now().plusHours(1));               // suspension implies it
        assertThatThrownBy(() -> guard.preHandle(req, new MockHttpServletResponse(), new Object()))
                .isInstanceOf(ForbiddenException.class);
    }

    private static void signIn(User user) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }
}
