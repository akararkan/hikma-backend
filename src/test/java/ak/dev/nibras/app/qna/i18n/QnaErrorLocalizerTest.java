package ak.dev.nibras.app.qna.i18n;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ConflictException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.messages.QnaMessages;
import ak.dev.nibras.app.common.messages.RbacMessages;
import ak.dev.nibras.app.common.security.RbacErrorLocalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The Q&amp;A and RBAC error texts: four languages each, English left exactly as thrown, codes never touched. */
class QnaErrorLocalizerTest {

    private final QnaErrorLocalizer qna = new QnaErrorLocalizer();
    private final RbacErrorLocalizer rbac = new RbacErrorLocalizer();

    private static MockHttpServletRequest in(String lang) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        if (lang != null) r.addHeader("X-App-Language", lang);
        return r;
    }

    @Test
    void everyEntryHasAllFourLanguagesAndNoneIsBlank() {
        for (Map<String, Map<String, String>> table : java.util.List.of(QnaErrorLocalizer.BY_CODE, QnaErrorLocalizer.BY_MESSAGE, RbacErrorLocalizer.TEXTS))
            table.forEach((k, v) -> {
                assertThat(v.keySet()).as(String.valueOf(k)).containsExactlyInAnyOrder("en", "ar", "ckb", "kmr");
                v.values().forEach(t -> assertThat(t).isNotBlank());
            });
        assertThat(QnaErrorLocalizer.LIMIT_TEMPLATE.keySet()).containsExactlyInAnyOrder("en", "ar", "ckb", "kmr");
    }

    @ParameterizedTest
    @ValueSource(strings = {"ar", "ckb", "kmr"})
    void everyQnaV2AndRbacCodeIsTranslatedAndEnglishIsLeftAlone(String lang) {
        for (String code : new String[]{QnaMessages.QUESTION_CLOSED, QnaMessages.ANSWERS_LOCKED, QnaMessages.QNA_REPLY_REACTIONS_DISABLED,
                QnaMessages.COVER_NOT_IMAGE, QnaMessages.COVER_TOO_LARGE, QnaMessages.MEDIA_NOT_READY}) {
            AppException ex = new BadRequestException("English as thrown", code);
            assertThat(qna.localize(ex, in(lang))).as("%s in %s", code, lang).isPresent().get().isNotEqualTo("English as thrown");
            assertThat(qna.localize(ex, in("en"))).as("English is left as thrown").isEmpty();
            assertThat(qna.localize(ex, in(null))).isEmpty();
        }
        for (String code : RbacErrorLocalizer.TEXTS.keySet()) {
            AppException ex = new ForbiddenException("English as thrown", code);
            assertThat(rbac.localize(ex, in(lang))).as("%s in %s", code, lang).isPresent();
            assertThat(rbac.localize(ex, in("en"))).isEmpty();
        }
    }

    @Test
    void theAnswerCapKeepsItsNumberInEveryLanguage() {
        AppException ex = new BadRequestException(QnaMessages.ANSWER_LIMIT_REACHED_MSG.formatted(5), QnaMessages.ANSWER_LIMIT_REACHED);
        for (String lang : new String[]{"ar", "ckb", "kmr"})
            assertThat(qna.localize(ex, in(lang))).hasValueSatisfying(s -> assertThat(s).contains("5").doesNotContain("%s"));
        assertThat(qna.localize(ex, in("en"))).isEmpty();
        assertThat(qna.localize(new BadRequestException("no number here", QnaMessages.ANSWER_LIMIT_REACHED), in("ar"))).isEmpty();
    }

    @Test
    void sharedGenericCodesAreTranslatedByTheirExactMessage() {
        AppException edit = new ForbiddenException(QnaMessages.EDIT_OWN_QUESTION_MSG);          // code ACCESS_FORBIDDEN, shared with every 403
        assertThat(qna.localize(edit, in("ar"))).hasValue("يمكنك تعديل سؤالك فقط.");
        AppException other = new ForbiddenException("Some unrelated forbidden message");
        assertThat(qna.localize(other, in("ar"))).as("unrelated 403s are untouched").isEmpty();
    }

    /** Every user-facing refusal constant in QnaMessages is either translated here or deliberately not (validation / internal). */
    @Test
    void everyQnaRefusalMessageIsCovered() throws Exception {
        java.util.Set<String> notUserRefusals = java.util.Set.of("AUTH_REQUIRED_MSG", "MISSING_FILE_MSG", "MISSING_COLLECTION_NAME_MSG",
                "MISSING_OLD_NAME_MSG", "MISSING_NEW_NAME_MSG", "ATTACHMENT_MISMATCH_MSG", "SOURCE_MISMATCH_MSG", "EMPTY_TITLE_SOURCE_MSG",
                "ANSWER_LIMIT_REACHED_MSG", "COVER_MEDIA_NOT_FOUND_MSG", "COVER_MEDIA_NOT_READY_MSG");   // templates / API-misuse / translated by code
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (Field f : QnaMessages.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) || !f.getName().endsWith("_MSG") || f.getName().startsWith("VAL_")) continue;
            if (notUserRefusals.contains(f.getName())) continue;
            String text = (String) f.get(null);
            boolean byMessage = QnaErrorLocalizer.BY_MESSAGE.containsKey(text);
            boolean byCode = QnaErrorLocalizer.BY_CODE.values().stream().anyMatch(m -> text.equals(m.get("en")));
            if (!byMessage && !byCode) missing.add(f.getName());
        }
        assertThat(missing).as("add these to QnaErrorLocalizer (or to notUserRefusals with a reason)").isEmpty();
    }

    @Test
    void codesStatusAndDetailsAreNeverChanged() {
        AppException ex = new ConflictException(QnaMessages.QNA_REPLY_REACTIONS_DISABLED_MSG, QnaMessages.QNA_REPLY_REACTIONS_DISABLED);
        qna.localize(ex, in("ckb"));
        assertThat(ex.getErrorCode()).isEqualTo("QNA_REPLY_REACTIONS_DISABLED");
        assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ex.getMessage()).isEqualTo(QnaMessages.QNA_REPLY_REACTIONS_DISABLED_MSG);
        assertThat(RbacMessages.TAKEDOWN_REASON_REQUIRED).isEqualTo("TAKEDOWN_REASON_REQUIRED");
    }

    @Test
    void theFilterWrittenImpersonationRefusalsAreLocalizedToo() {
        assertThat(RbacErrorLocalizer.textFor("IMPERSONATION_READ_ONLY", in("kmr"), "english")).isNotEqualTo("english");
        assertThat(RbacErrorLocalizer.textFor("IMPERSONATION_READ_ONLY", in("en"), "english")).isEqualTo("english");
        assertThat(RbacErrorLocalizer.textFor(RbacMessages.IMPERSONATION_PRIVATE_BLOCKED, in("ar"), "english")).isNotEqualTo("english");
    }
}
