package ak.dev.nibras.app.common.exception;

import jakarta.servlet.RequestDispatcher;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** A malformed public path (rejected before the guest filter: empty or encoded segment) answers the SAME 404 as a missing item, never a distinct 400. */
class GuestErrorDispatchTest {

    private static MockHttpServletRequest dispatch(String originalUri, int status) {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/error");
        r.setAttribute(RequestDispatcher.ERROR_REQUEST_URI, originalUri);
        r.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, status);
        return r;
    }

    @Test
    void malformedPublicSegmentsGetTheOneGuest404() {
        ApiErrorController c = new ApiErrorController();
        ResponseEntity<?> missing = c.handleError(dispatch("/api/v1/public/posts/0e0e0e0e-0000-0000-0000-000000000000", 404));
        for (String uri : new String[]{"/api/v1/public/posts//comments", "/api/v1/public/users/%2e%2e", "/api/v1/public/users/%2e%2e/posts"}) {
            ResponseEntity<?> r = c.handleError(dispatch(uri, 400));
            assertEquals(404, r.getStatusCode().value(), uri);
            assertEquals(missing.getHeaders(), r.getHeaders(), uri);
            assertEquals("{\"status\":404,\"error\":\"not_found\"}", new String((byte[]) r.getBody(), StandardCharsets.UTF_8), uri);
        }
    }

    @Test
    void otherPathsKeepTheirErrorShape() {
        ApiErrorController c = new ApiErrorController();
        ResponseEntity<?> r = c.handleError(dispatch("/api/v1/posts//comments", 400));
        assertEquals(400, r.getStatusCode().value());
        assertNotEquals("{\"status\":404,\"error\":\"not_found\"}", String.valueOf(r.getBody()));
    }

    @Test
    void aServerErrorOnAPublicPathIsNotDisguisedAs404() {
        ResponseEntity<?> r = new ApiErrorController().handleError(dispatch("/api/v1/public/reels", 500));
        assertEquals(500, r.getStatusCode().value());
    }
}
