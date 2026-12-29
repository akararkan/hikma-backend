package ak.dev.nibras.app.audit.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SignupAuditRedactionTest {

    @Test
    void theSessionIdIsReplacedByAPattern() {
        String p = "/api/v1/signup/session/123e4567-e89b-12d3-a456-426614174000";
        assertTrue(AuditLoggingInterceptor.isSignupPath(p));
        assertEquals("/api/v1/signup/session/{id}", AuditLoggingInterceptor.redactSignupPath(p));
    }

    @Test
    void otherPathsAreNotSignupPaths() {
        assertFalse(AuditLoggingInterceptor.isSignupPath("/api/v1/posts/123e4567-e89b-12d3-a456-426614174000"));
        assertFalse(AuditLoggingInterceptor.isSignupPath("/api/v1/signupx"));
    }
}
