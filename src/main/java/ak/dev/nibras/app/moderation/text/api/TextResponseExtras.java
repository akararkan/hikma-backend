package ak.dev.nibras.app.moderation.text.api;

import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Remembers, for the request being served, what text moderation v2 added to a write ({@code held}, {@code decisionId}, {@code messageKey},
 * {@code limited}, {@code hint}). {@link TextModerationResponseAdvice} puts it into the JSON answer of that write, so every content service gets the
 * extra fields without a change of its own DTO and old apps simply ignore them. A request without extras is not touched at all.
 */
public final class TextResponseExtras {

    static final String ATTRIBUTE = "modtext.response.extras";

    private TextResponseExtras() {
    }

    /** Called by the moderation pipeline for every outcome v2 decided. A refusal (block) is not remembered: it travels in the error envelope. */
    public static void remember(ModerationOutcome outcome) {
        if (outcome == null || outcome.text() == null || outcome.rejected()) return;
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        if (ra == null) return;
        Map<String, Object> m = new LinkedHashMap<>();
        if (outcome.held()) {
            m.put("held", true);
            m.put("messageKey", outcome.messageKey() == null ? "mod.hold" : outcome.messageKey());
            if (outcome.decisionId() != null) m.put("decisionId", outcome.decisionId().toString());
        }
        if (outcome.limited()) {
            m.put("limited", true);
            if (outcome.decisionId() != null) m.putIfAbsent("decisionId", outcome.decisionId().toString());
        }
        if (outcome.hint() != null) m.put("hint", outcome.hint());
        if (outcome.supportCard()) m.put("supportCard", true);
        if (m.isEmpty()) return;
        @SuppressWarnings("unchecked")
        Map<String, Object> old = (Map<String, Object>) ra.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        if (old != null) {
            old.putAll(m);                                                              // several submissions in one request: the later wins
        } else {
            ra.setAttribute(ATTRIBUTE, m, RequestAttributes.SCOPE_REQUEST);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> take() {
        RequestAttributes ra = RequestContextHolder.getRequestAttributes();
        return ra == null ? null : (Map<String, Object>) ra.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
    }
}
