package ak.dev.nibras.app.common.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IdempotencyFilterTest {

    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> ops = mock(ValueOperations.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final IdempotencyFilter filter = new IdempotencyFilter(redis,
            new ObjectMapper().registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule()));

    IdempotencyFilterTest() {
        when(redis.opsForValue()).thenReturn(ops);
    }

    private static MockHttpServletRequest request(String body) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/posts");
        req.addHeader("Idempotency-Key", "k-1");
        req.setContentType("application/json");
        req.setContent(body.getBytes());
        return req;
    }

    @Test
    void aSecondCopyWhileTheFirstRunsIsRefused() throws Exception {
        when(ops.get(anyString())).thenReturn(null);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request("{\"body\":\"x\"}"), res, chain);

        assertThat(res.getStatus()).isEqualTo(409);
        assertThat(res.getContentAsString()).contains("IDEMPOTENCY_IN_PROGRESS");
        assertThat(chain.getRequest()).isNull();                    // the handler never ran
    }

    @Test
    void theHandlerReadsTheBodyAndTheLockIsReleased() throws Exception {
        when(ops.get(anyString())).thenReturn(null);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        MockHttpServletResponse res = new MockHttpServletResponse();
        String[] seen = new String[1];
        MockFilterChain chain = new MockFilterChain(new jakarta.servlet.http.HttpServlet() { }, (rq, rs, ch) -> {
            seen[0] = new String(rq.getInputStream().readAllBytes());
            ((jakarta.servlet.http.HttpServletResponse) rs).setStatus(201);
        });

        filter.doFilter(request("{\"body\":\"hello\"}"), res, chain);

        assertThat(seen[0]).isEqualTo("{\"body\":\"hello\"}");
        verify(redis).delete(startsWith("idem-lock:"));
        verify(ops).set(startsWith("idem:"), contains("fingerprint"), any(Duration.class));
    }
}
