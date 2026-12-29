package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class NscErrorLocalizerTest {

    private final NscErrorLocalizer localizer = new NscErrorLocalizer();

    private static MockHttpServletRequest req(String lang) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        if (lang != null) r.addHeader("X-App-Language", lang);
        return r;
    }

    @Test void everyCodeHasAllFourLanguagesAndEnglishIsTheThrownText() {
        for (var e : NscErrorLocalizer.BY_CODE.entrySet()) {
            assertThat(e.getValue()).as(e.getKey()).containsKeys("en", "ar", "ckb", "kmr");
            e.getValue().values().forEach(v -> assertThat(v).isNotBlank());
        }
    }

    @Test void localizesByCodeAndLeavesTheCodeAlone() {
        AppException ex = NscErrors.of(org.springframework.http.HttpStatus.NOT_FOUND, NscErrors.LINK_NOT_FOUND, NscErrors.LINK_NOT_FOUND_MSG);
        assertThat(localizer.localize(ex, req("ar"))).hasValue("هذا المحتوى غير متاح.");
        assertThat(localizer.localize(ex, req("ckb"))).hasValue("ئەم ناوەڕۆکە بەردەست نییە.");
        assertThat(localizer.localize(ex, req("kmr"))).hasValue("Ev naverok nayê dîtin.");
        assertThat(localizer.localize(ex, req("en"))).isEmpty();          // English goes out as thrown
        assertThat(localizer.localize(ex, req(null))).isEmpty();
        assertThat(ex.getErrorCode()).isEqualTo("LINK_NOT_FOUND");
    }

    @Test void tooManyRecipientsKeepsTheNumber() {
        AppException ex = NscErrors.badRequest(NscErrors.SHARE_TOO_MANY_RECIPIENTS, NscErrors.SHARE_TOO_MANY_RECIPIENTS_MSG.formatted(10));
        assertThat(localizer.localize(ex, req("ar")).orElseThrow()).contains("10");
        assertThat(localizer.localize(ex, req("kmr")).orElseThrow()).contains("10");
    }

    @Test void unknownCodesAreNotOurs() {
        assertThat(localizer.localize(NscErrors.badRequest("SOMETHING_ELSE", "x"), req("ar"))).isEmpty();
        assertThat(localizer.localize(null, req("ar"))).isEmpty();
    }
}
