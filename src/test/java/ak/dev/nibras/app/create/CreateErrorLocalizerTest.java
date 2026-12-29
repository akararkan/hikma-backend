package ak.dev.nibras.app.create;

import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class CreateErrorLocalizerTest {

    CreateErrorLocalizer loc = new CreateErrorLocalizer();

    private static AppException ex(String code) { return new AppException("english", HttpStatus.BAD_REQUEST, code); }

    @Test
    void everyCodeHasAllFourLanguages() {
        for (var e : CreateErrorLocalizer.TEXTS.entrySet()) {
            assertThat(e.getValue().keySet()).as(e.getKey()).containsExactlyInAnyOrder("en", "ar", "ckb", "kmr");
            e.getValue().values().forEach(v -> assertThat(v).isNotBlank());
        }
    }

    @Test
    void theHeaderBeatsTheQueryBeatsAcceptLanguage() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.addParameter("lang", "ar");
        r.addHeader("Accept-Language", "kmr");
        assertThat(loc.localize(ex("LAYOUT_INVALID"), r)).hasValueSatisfying(s -> assertThat(s).contains("التخطيط"));
        r.addHeader("X-App-Language", "ckb");
        assertThat(loc.localize(ex("LAYOUT_INVALID"), r)).hasValueSatisfying(s -> assertThat(s).contains("ڕێکخستنە"));
    }

    @Test
    void unknownLanguagesFallBackToEnglish() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.addHeader("X-App-Language", "fr");
        assertThat(loc.localize(ex("TOO_MANY_ITEMS"), r)).hasValue("You can add up to 10 photos or videos.");
    }

    @Test
    void otherCodesAreLeftAlone() {
        assertThat(loc.localize(ex("SOMETHING_ELSE"), new MockHttpServletRequest())).isEmpty();
        assertThat(loc.localize(new AppException("x", HttpStatus.BAD_REQUEST), new MockHttpServletRequest())).isEmpty();
    }
}
