package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

/** BF1: localized chat error texts (drafts) — numbers carried over, codes untouched, chat routes only. */
class ChatErrorTextsTest {

    @Test
    void translatesAndCarriesTheNumbersOver() {
        String en = "You can send up to 10 attachments at once.";
        assertEquals("يمكنك إرسال ما يصل إلى 10 مرفقات في المرة الواحدة.", ChatErrorTexts.translate(en, "CHAT_TOO_MANY_ATTACHMENTS", "ar"));
        assertTrue(ChatErrorTexts.translate(en, null, "ckb").contains("10"));
        assertTrue(ChatErrorTexts.translate(en, null, "kmr").contains("10"));
        String two = ChatErrorTexts.translate("The group name must be 1 to 64 characters.", null, "kmr");
        assertEquals("Navê komê divê ji 1 heta 64 tîpan be.", two, "numbers go back in order");
    }

    @Test
    void theSameTemplateMatchesWhateverTheConfiguredLimit() {
        assertNotNull(ChatErrorTexts.translate("You can forward to at most 3 chats at once.", null, "ar"));
        assertNotNull(ChatErrorTexts.translate("You can forward to at most 25 chats at once.", null, "ar"));
    }

    @Test
    void englishAndUnknownTextsStayUntouched() {
        assertNull(ChatErrorTexts.translate("This group is full.", null, "en"));
        assertNull(ChatErrorTexts.translate("Some text nobody translated.", null, "ar"));
        assertNull(ChatErrorTexts.translate("This group is full.", null, "fr"));
        assertNull(ChatErrorTexts.translate(null, null, "ar"));
    }

    @Test
    void rateLimitsAreTranslatedByCodeBecauseTheirEnglishEmbedsAnInternalKey() {
        String en = new RateLimitExceededException("chat-slow-1234", 10).getMessage();
        assertEquals(ChatErrorTexts.RATE_LIMITED_EN, ChatErrorTexts.translate(en, "RATE_LIMITED", "en"),
                "even English gets the friendly text instead of the internal limiter key");
        assertTrue(ChatErrorTexts.translate(en, "RATE_LIMITED", "ckb").startsWith("تۆ"));
    }

    @Test
    void languageTagsNormalise() {
        assertEquals("ar", ChatErrorTexts.normalise("ar-IQ,ar;q=0.9,en;q=0.8"));
        assertEquals("ckb", ChatErrorTexts.normalise("ckb-IQ"));
        assertEquals("ckb", ChatErrorTexts.normalise("ku-Arab"));
        assertEquals("kmr", ChatErrorTexts.normalise("ku"));
        assertEquals("kmr", ChatErrorTexts.normalise("ku_Latn"));
        assertEquals("en", ChatErrorTexts.normalise(null));
        assertEquals("en", ChatErrorTexts.normalise("en-GB"));
    }

    @Test
    void everyEntryHasAllThreeTranslationsWithMatchingNumberSlots() {
        assertTrue(ChatErrorTexts.size() > 90);
        ChatErrorTexts.all().forEach((en, tr) -> {
            long slots = en.chars().filter(c -> c == '#').count();
            for (String t : tr) {
                assertNotNull(t, en);
                assertFalse(t.isBlank(), en);
                assertEquals(slots, t.chars().filter(c -> c == '#').count(), "number slots of: " + en + " → " + t);
                assertFalse(t.contains("{"), "no unfilled placeholders: " + t);
            }
        });
    }

    @Test
    void theLocalizerOnlyTouchesChatRoutesAndNeverTheCode() {
        ChatErrorLocalizer l = new ChatErrorLocalizer(new ChatExtrasProperties());
        AppException ex = new BadRequestException("This group is full.", "GROUP_FULL");
        MockHttpServletRequest chat = new MockHttpServletRequest("POST", "/api/v1/conversations/x/members");
        chat.addHeader("Accept-Language", "ar");
        assertEquals("هذه المجموعة ممتلئة.", l.localize(ex, chat).orElseThrow());
        assertEquals("GROUP_FULL", ex.getErrorCode());

        MockHttpServletRequest other = new MockHttpServletRequest("POST", "/api/v1/posts");
        other.addHeader("Accept-Language", "ar");
        assertTrue(l.localize(ex, other).isEmpty());

        MockHttpServletRequest appLang = new MockHttpServletRequest("GET", "/api/v1/chat/settings");
        appLang.addHeader("Accept-Language", "ar");
        appLang.addHeader("X-App-Language", "kmr");                     // the app's own language setting wins
        assertEquals("Ev kom tije ye.", l.localize(ex, appLang).orElseThrow());

        ChatExtrasProperties off = new ChatExtrasProperties();
        off.getErrors().setLocalize(false);
        assertTrue(new ChatErrorLocalizer(off).localize(ex, chat).isEmpty());
    }
}
