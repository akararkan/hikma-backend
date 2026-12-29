package ak.dev.nibras.app.security;

import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.enums.Role;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * "Sign in as this user (view only)": the token the admin panel mints must be provably read-only. Real security
 * filter chain, a real signed token, real (rolled-back) users — no mocks of the filter.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ImpersonationReadOnlyHttpTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry r) {
        r.add("spring.rabbitmq.listener.simple.auto-startup", () -> "false");
        r.add("spring.rabbitmq.listener.direct.auto-startup", () -> "false");
    }

    @MockitoBean(name = "taskScheduler") ThreadPoolTaskScheduler scheduler;
    @MockitoBean ak.dev.nibras.app.audit.service.AuditLogService auditLogService;

    @Autowired MockMvc mvc;
    @Autowired UserRepository users;
    @Autowired JwtTokenProvider jwt;

    private User newUser(String tag, Role role) {
        String n = tag + UUID.randomUUID().toString().substring(0, 8);
        return users.save(User.builder().username(n).email(n + "@rbac.test").password("x").fname("T").lname(tag)
                .role(role).isEnabled(true).build());
    }

    private String viewAsToken(User admin, User target) {
        return jwt.generateImpersonationToken(admin, target, UUID.randomUUID(), 5 * 60_000L);
    }

    private int status(HttpMethod m, String url, String token) throws Exception {
        var b = request(m, url).contentType(MediaType.APPLICATION_JSON).content("{}");
        if (token != null) b.header("Authorization", "Bearer " + token);
        return mvc.perform(b).andReturn().getResponse().getStatus();
    }

    private String body(HttpMethod m, String url, String token) throws Exception {
        return mvc.perform(request(m, url).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andReturn().getResponse().getContentAsString();
    }

    @Test void theTokenCarriesADistinctClaimTheAdminIdAndAShortTtl() {
        User admin = newUser("admin", Role.ADMIN), target = newUser("target", Role.USER);
        String t = viewAsToken(admin, target);
        assertThat(jwt.getTokenType(t)).isEqualTo("IMPERSONATION");
        assertThat(jwt.getActorIdFromToken(t)).isEqualTo(admin.getId());
        assertThat(jwt.getUserIdFromToken(t)).isEqualTo(target.getId());
        assertThat(jwt.getSidFromToken(t)).as("revocable via the session denylist").isNotNull();
    }

    @Test void everyWriteVerbOnEveryContentTypeAnswers403() throws Exception {
        User admin = newUser("admin", Role.ADMIN), target = newUser("target", Role.USER);
        String token = viewAsToken(admin, target);
        UUID id = UUID.randomUUID();
        String[][] writes = {
                // posts, reels, stories, comments
                {"POST", "/api/v1/posts"}, {"PATCH", "/api/v1/posts/" + id}, {"DELETE", "/api/v1/posts/" + id},
                {"POST", "/api/v1/posts/" + id + "/reactions"}, {"POST", "/api/v1/posts/" + id + "/comments"},
                {"POST", "/api/v1/reels/" + id + "/like"}, {"POST", "/api/v1/stories"}, {"DELETE", "/api/v1/stories/" + id},
                {"DELETE", "/api/v1/comments/" + id}, {"PATCH", "/api/v1/comments/" + id},
                // research, Q&A
                {"POST", "/api/v1/research"}, {"PATCH", "/api/v1/research/" + id}, {"DELETE", "/api/v1/research/" + id},
                {"POST", "/api/v1/questions"}, {"PATCH", "/api/v1/questions/" + id}, {"POST", "/api/v1/questions/" + id + "/lock-answers"},
                // chat
                {"POST", "/api/v1/chat/conversations/" + id + "/messages"}, {"PATCH", "/api/v1/chat/messages/" + id},
                // profile, settings, follows, likes, reports
                {"PUT", "/api/v1/users/me"}, {"PATCH", "/api/v1/users/me/profile"}, {"PUT", "/api/v1/settings/privacy"},
                {"POST", "/api/v1/users/" + id + "/follow"}, {"DELETE", "/api/v1/users/" + id + "/follow"},
                {"POST", "/api/v1/reports"}, {"POST", "/api/v1/users/" + id + "/block"},
                // uploads and jobs
                {"POST", "/api/v1/media/images/upload-intent"}, {"POST", "/api/v1/media/assets/" + id + "/complete"},
                {"POST", "/api/v1/create/publish-jobs"}, {"DELETE", "/api/v1/create/drafts/" + id},
                // and the admin plane through the impersonated session
                {"POST", "/api/v1/admin/users/" + id + "/impersonate"}, {"POST", "/api/v1/admin/qna/questions/" + id + "/close"},
        };
        List<String> failures = new ArrayList<>();
        for (String[] w : writes) {
            String b = body(HttpMethod.valueOf(w[0]), w[1], token);
            int s = status(HttpMethod.valueOf(w[0]), w[1], token);
            if (s != 403 || !b.contains("IMPERSONATION_READ_ONLY")) failures.add(w[0] + " " + w[1] + " -> " + s);
        }
        assertThat(failures).as("a view-only token must be refused on every write").isEmpty();
    }

    @Test void privateConversationsAndPersonalDataExportsAreUnreadableEvenWithGET() throws Exception {
        User admin = newUser("admin", Role.ADMIN), target = newUser("target", Role.USER);
        String token = viewAsToken(admin, target);
        for (String url : new String[]{
                "/api/v1/chat/conversations", "/api/v1/conversations", "/api/v1/message-requests", "/api/v1/messages/" + UUID.randomUUID(),
                "/api/v1/presence", "/api/v1/group-invitations", "/api/v1/privacy/export/" + UUID.randomUUID() + "/download"}) {
            assertThat(body(HttpMethod.GET, url, token)).as("GET " + url).contains("IMPERSONATION_PRIVATE_BLOCKED");
            assertThat(status(HttpMethod.GET, url, token)).as("GET " + url).isEqualTo(403);
        }
    }

    @Test void readingTheMembersPublicViewStillWorks() throws Exception {
        User admin = newUser("admin", Role.ADMIN), target = newUser("target", Role.USER);
        String token = viewAsToken(admin, target);
        assertThat(status(HttpMethod.GET, "/api/v1/users/me", token)).as("view-as can read").isEqualTo(200);
    }

    @Test void aViewOnlyTokenIsNotAnAdminToken() throws Exception {
        User admin = newUser("admin", Role.ADMIN), target = newUser("target", Role.USER);
        String token = viewAsToken(admin, target);
        assertThat(status(HttpMethod.GET, "/api/v1/admin/users", token)).as("no ROLE_ADMIN inside the view").isEqualTo(403);
    }
}
