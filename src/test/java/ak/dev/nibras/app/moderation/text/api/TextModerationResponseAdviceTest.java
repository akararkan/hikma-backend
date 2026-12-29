package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The extras of a v2 decision reach the JSON answer of the write, additively, only for this request, never over an existing field. */
class TextModerationResponseAdviceTest {

    private final TextModerationResponseAdvice advice = new TextModerationResponseAdvice(new ObjectMapper());

    @BeforeEach
    void request() {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static ModerationOutcome outcome(ModerationStatus status, ModerationOutcome.TextExtras extras) {
        return new ModerationOutcome(status, UUID.randomUUID(), null, 0, null, "TEXT_V2", LocalDateTime.now()).withText(extras);
    }

    private Object write(Object body) {
        return advice.beforeBodyWrite(body, null, null, MappingJackson2HttpMessageConverter.class, null, null);
    }

    @Test
    void aHeldWriteGetsHeldDecisionIdAndMessageKeyAndKeepsItsOwnFields() {
        UUID id = UUID.randomUUID();
        TextResponseExtras.remember(outcome(ModerationStatus.IN_REVIEW, new ModerationOutcome.TextExtras(id, "mod.hold", true, false, false, null, false, "comment")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", "c1");
        body.put("held", false);                                  // an existing field is never overwritten
        Object out = write(body);
        Map<?, ?> n = (Map<?, ?>) out;
        assertThat(n.get("id")).isEqualTo("c1");
        assertThat(n.get("held")).isEqualTo(false);
        assertThat(n.get("decisionId")).isEqualTo(id.toString());
        assertThat(n.get("messageKey")).isEqualTo("mod.hold");
    }

    @Test
    void aLimitedWriteAndAChatHintAreAdded() {
        UUID id = UUID.randomUUID();
        TextResponseExtras.remember(outcome(ModerationStatus.APPROVED, new ModerationOutcome.TextExtras(id, null, true, true, false, "mod.nudgeSent", false, "chat")));
        Map<?, ?> n = (Map<?, ?>) write(Map.of("id", "m1"));
        assertThat(n.get("limited")).isEqualTo(true);
        assertThat(n.get("hint")).isEqualTo("mod.nudgeSent");
    }

    @Test
    void aRequestWithNoExtrasAndABlockAreUntouched() {
        Map<String, Object> body = Map.of("id", "x");
        assertThat(write(body)).isSameAs(body);
        TextResponseExtras.remember(outcome(ModerationStatus.REJECTED, new ModerationOutcome.TextExtras(UUID.randomUUID(), "mod.block", true, false, false, null, false, "comment")));
        assertThat(write(body)).as("a refusal travels in the error envelope, not here").isSameAs(body);
        TextResponseExtras.remember(null);
        TextResponseExtras.remember(ModerationOutcome.passthrough("x"));
        assertThat(write(body)).isSameAs(body);
    }

    @Test
    void textAndArraysPassThroughAndAnotherConverterIsNotTouched() {
        TextResponseExtras.remember(outcome(ModerationStatus.IN_REVIEW, new ModerationOutcome.TextExtras(UUID.randomUUID(), "mod.hold", true, false, false, null, false, "post")));
        assertThat(write("plain")).isEqualTo("plain");
        java.util.List<String> list = java.util.List.of("a");
        assertThat(write(list)).isSameAs(list);
        assertThat(advice.supports(null, org.springframework.http.converter.StringHttpMessageConverter.class)).isFalse();
        assertThat(advice.supports(null, MappingJackson2HttpMessageConverter.class)).isTrue();
    }

    @Test
    void noRequestAtAllIsFine() {
        RequestContextHolder.resetRequestAttributes();
        TextResponseExtras.remember(outcome(ModerationStatus.IN_REVIEW, new ModerationOutcome.TextExtras(UUID.randomUUID(), "mod.hold", true, false, false, null, false, "post")));
        Map<String, Object> body = Map.of("id", "x");
        assertThat(write(body)).isSameAs(body);
    }

    /** A stand-in whose simple name is the one Jackson 3 gives its converter (review fix LOW 7). */
    static class JacksonJsonHttpMessageConverter extends MappingJackson2HttpMessageConverter {
    }

    @Test
    void theAdviceAppliesToJackson2AndJackson3ConvertersButNotToStringsOrXml() {
        assertThat(advice.supports(null, MappingJackson2HttpMessageConverter.class)).isTrue();
        assertThat(advice.supports(null, JacksonJsonHttpMessageConverter.class)).isTrue();
        assertThat(advice.supports(null, org.springframework.http.converter.StringHttpMessageConverter.class)).isFalse();
    }
}
