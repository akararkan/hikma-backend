package ak.dev.nibras.app.common.exception;

import ak.dev.nibras.app.common.dto.ApiErrorResponse;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.bind.MethodArgumentNotValidException;

import static org.junit.jupiter.api.Assertions.*;

class GlobalExceptionHandlerRedactionTest {

    private ResponseEntity<ApiErrorResponse> run(String uri) throws Exception {
        BeanPropertyBindingResult br2 = new BeanPropertyBindingResult(new Object(), "dto");
        br2.addError(new org.springframework.validation.FieldError("dto", "phone", "SENSITIVE-VALUE", false, null, null, "is not valid"));
        MethodParameter mp = new MethodParameter(Object.class.getMethod("toString"), -1);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        return new GlobalExceptionHandler().handleValidation(new MethodArgumentNotValidException(mp, br2), req);
    }

    @Test
    void signupAndContactsRequestsDoNotEchoTheRejectedValue() throws Exception {
        for (String uri : new String[]{"/api/v1/signup/phone", "/api/v1/signup/otp/verify", "/api/v1/me/contacts/match", "/api/v1/me/contacts"}) {
            ApiErrorResponse body = run(uri).getBody();
            assertEquals(1, body.getFieldErrors().size());
            assertEquals("phone", body.getFieldErrors().get(0).getField());
            assertEquals("is not valid", body.getFieldErrors().get(0).getMessage());
            assertNull(body.getFieldErrors().get(0).getRejectedValue(), uri);
        }
    }

    @Test
    void otherRequestsKeepTheirBehaviour() throws Exception {
        assertEquals("SENSITIVE-VALUE", run("/api/v1/posts").getBody().getFieldErrors().get(0).getRejectedValue());
    }

    @Test
    void sensitivePathDetection() {
        MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/v1/signup/session/abc");
        assertTrue(GlobalExceptionHandler.isSensitiveValuePath(r));
        assertFalse(GlobalExceptionHandler.isSensitiveValuePath(new MockHttpServletRequest("GET", "/api/v1/signupx")));
    }
}
