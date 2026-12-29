package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Search is never refused and a query is never stored by text moderation (BRIEF 7.1). This answers one question for the search code: "is this query
 * LIMITED?" When it is, suggestions and autocomplete for it are empty, nothing is written to the query log or the person's search history, and no
 * "related searches" come back. The search itself still runs. Mode {@code off} (the default) always answers false, so nothing changes. Word list only:
 * no model call on a keystroke. Never throws.
 */
@Component
public class TextSearchGate {

    private static final int LIMIT_RANK = TextMod.ACTIONS.indexOf("limit");

    private final TextModerationService service;

    public TextSearchGate(TextModerationService service) {
        this.service = service;
    }

    public boolean limited(UUID userId, String query) {
        try {
            return service.peekAction(userId, "search", query).map(a -> TextMod.ACTIONS.indexOf(a) >= LIMIT_RANK).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
