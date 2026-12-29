package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.security.jwt.JwtAuthenticationFilter;
import ak.dev.nibras.app.security.jwt.JwtCookieUtil;
import ak.dev.nibras.app.security.jwt.JwtTokenProvider;
import ak.dev.nibras.app.security.session.SessionDenylist;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.UserDetailsService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** The public policy route must not authenticate: a stale token on it is still a 200 for the app, while any other route answers 401 as before. */
class AppUpdateJwtSkipTest {

    private final JwtTokenProvider provider = mock(JwtTokenProvider.class);      // validateToken(...) is false for every token

    private JwtAuthenticationFilter filter() {
        return new JwtAuthenticationFilter(provider, mock(JwtCookieUtil.class), mock(UserDetailsService.class), new ObjectMapper().findAndRegisterModules(), mock(SessionDenylist.class));
    }

    private MockHttpServletResponse run(String path) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
        req.setServletPath(path);
        req.addHeader("Authorization", "Bearer stale.or.garbage");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter().doFilter(req, res, chain);
        if (res.getStatus() == 200) assertThat(chain.getRequest()).as("passed on").isNotNull();
        return res;
    }

    @Test
    void thePolicyRouteSkipsTheJwtFilterAndOtherRoutesStillAnswer401() throws Exception {
        assertThat(run("/api/v1/app/version-policy").getStatus()).isEqualTo(200);
        verifyNoInteractions(provider);
        assertThat(run("/api/v1/app/config").getStatus()).as("the neighbour is still authenticated when a token is sent").isEqualTo(401);
        assertThat(run("/api/v1/app/version-policy/x").getStatus()).as("only the exact route is skipped").isEqualTo(401);
    }
}
