package ak.dev.nibras.app.user.privacy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

/** §1.1 follow-state truth table and the §7 error texts (docs/privacy/PRIVATE_ACCOUNTS.md). */
class FollowStateAndErrorsTest {

    @ParameterizedTest(name = "self={0} iFollow={1} theyFollow={2} requested={3} → {4}")
    @CsvSource({
            "true,  false, false, false, SELF",
            "true,  true,  true,  true,  SELF",
            "false, true,  true,  false, MUTUAL",
            "false, true,  false, false, FOLLOWING",
            "false, true,  false, true,  FOLLOWING",   // a stale request never outranks a real follow
            "false, false, false, true,  REQUESTED",
            "false, false, true,  true,  REQUESTED",   // REQUESTED wins over FOLLOWS_YOU (the viewer already acted)
            "false, false, true,  false, FOLLOWS_YOU",
            "false, false, false, false, NONE"
    })
    void truthTable(boolean self, boolean iFollow, boolean theyFollow, boolean requested, FollowState expected) {
        assertEquals(expected, FollowState.of(self, iFollow, theyFollow, requested));
    }

    @ParameterizedTest
    @CsvSource({
            "ckb, ckb", "ckb-IQ, ckb", "ku-Arab, ckb", "ku-IQ, ckb",
            "kmr, kmr", "ku, kmr", "ku-TR, kmr",
            "ar, ar", "ar-IQ, ar", "'ar,en;q=0.8', ar",
            "en, en", "en-US, en", "fr, en", "'', en"
    })
    void languageNormalization(String raw, String expected) {
        assertEquals(expected, PrivacyErrorLocalizer.normalize(raw));
    }

    @Test
    void everyCodeHasAllFourLanguages() {
        for (var e : PrivacyErrorLocalizer.TEXTS.entrySet()) {
            for (String lang : new String[]{"en", "ar", "ckb", "kmr"}) {
                String t = e.getValue().get(lang);
                assertNotNull(t, e.getKey() + " missing " + lang);
                assertFalse(t.isBlank());
            }
        }
    }

    @Test
    void localizerPrefersAppLanguageHeaderAndTouchesOnlyItsCodes() {
        PrivacyErrorLocalizer loc = new PrivacyErrorLocalizer();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-App-Language", "ar");
        req.addHeader("Accept-Language", "en");
        assertEquals("هذا الحساب خاص.", loc.localize(PrivacyErrors.accountPrivate(), req).orElseThrow());
        assertTrue(loc.localize(new ak.dev.nibras.app.common.exception.AppException("x",
                org.springframework.http.HttpStatus.BAD_REQUEST, "SOMETHING_ELSE"), req).isEmpty());
    }

    @Test
    void errorCodesAndStatuses() {
        assertEquals(403, PrivacyErrors.accountPrivate().getStatus().value());
        assertEquals("ACCOUNT_PRIVATE", PrivacyErrors.accountPrivate().getErrorCode());
        assertEquals(404, PrivacyErrors.requestNotFound().getStatus().value());
        assertEquals(429, PrivacyErrors.rateLimited(60).getStatus().value());
        assertEquals(60, PrivacyErrors.rateLimited(60).getDetails().get("limitPerHour"));
        assertEquals(400, PrivacyErrors.invalidPrivacy().getStatus().value());
    }
}
