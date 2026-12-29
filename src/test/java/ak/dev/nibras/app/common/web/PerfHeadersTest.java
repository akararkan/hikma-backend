package ak.dev.nibras.app.common.web;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Perf brief §5.3: Server-Timing on API responses; ETag/304 + Cache-Control only on the static allow-list. */
class PerfHeadersTest {

    @RestController
    static class Stub {
        @GetMapping("/api/v1/topics") Map<String, Object> topics() { return Map.of("items", java.util.List.of("a", "b")); }
        @GetMapping("/api/v1/feed/for-you") Map<String, Object> feed() { return Map.of("items", java.util.List.of()); }
    }

    private MockMvc mvc() {
        StaticResponseCacheConfig cfg = new StaticResponseCacheConfig();
        FilterRegistrationBean<?> etag = cfg.staticEtagFilter();
        FilterRegistrationBean<?> cache = cfg.staticCacheControlFilter();
        return MockMvcBuilders.standaloneSetup(new Stub())
                .addFilters(new ServerTimingFilter())
                .addFilter(cache.getFilter(), "/api/v1/topics", "/api/v1/feed/i18n")
                .addFilter(etag.getFilter(), "/api/v1/topics", "/api/v1/feed/i18n")
                .build();
    }

    @Test
    void apiResponsesCarryServerTiming() throws Exception {
        String h = mvc().perform(get("/api/v1/feed/for-you").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk()).andReturn().getResponse().getHeader("Server-Timing");
        assertNotNull(h);
        assertTrue(h.matches("app;dur=\\d+\\.\\d"), h);
    }

    @Test
    void personalizedEndpointsAreNeverCacheable() throws Exception {
        var res = mvc().perform(get("/api/v1/feed/for-you")).andReturn().getResponse();
        assertNull(res.getHeader("ETag"));
        assertNull(res.getHeader("Cache-Control"));
    }

    @Test
    void staticEndpointRevalidatesWith304() throws Exception {
        MockMvc mvc = mvc();
        var first = mvc.perform(get("/api/v1/topics")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "public, max-age=300")).andReturn().getResponse();
        String etag = first.getHeader("ETag");
        assertNotNull(etag);
        var second = mvc.perform(get("/api/v1/topics").header("If-None-Match", etag)).andReturn().getResponse();
        assertEquals(304, second.getStatus());
        assertEquals(0, second.getContentAsByteArray().length);
    }
}
