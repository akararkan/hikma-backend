package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.ContentRejectedException;
import ak.dev.nibras.app.common.messages.ModerationMessages;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Text moderation v2 for the words a person puts on THEMSELVES: user name, display name, first and last name, bio, location, institution, academic
 * title, link and contact labels (BRIEF 7.2). Called by the services that save them, BEFORE anything is saved, for every text field of one request, so
 * a refusal can never leave a half-saved profile.
 *
 * <ul>
 *   <li>mode {@code off} (every surface starts there): {@link #check} answers {@code CLEAN} without reading the text. Nothing changes.</li>
 *   <li>block or escalate: {@code 400 CONTENT_REJECTED} with {@code messageKey mod.blockName} (names) or {@code mod.block}, a decision id and
 *       {@code appealable}. The text is not saved.</li>
 *   <li>hold: a name has no "held" form, so it is refused like a block (the decision stays a hold, so an appeal can still say "this is fine" and
 *       the author sends it again). A bio is saved and marked LIMITED instead (only its owner sees it), with a review row for a person to read.</li>
 *   <li>limit: a bio is saved and marked LIMITED; any other field (a name, a location) is refused like a block, because it has no limited form.</li>
 * </ul>
 *
 * Never throws anything but the refusal. A failed check lets the text through (the decision row is the only record; nothing is lost).
 */
@Component
public class ProfileTextGate {

    public enum Verdict { CLEAN, LIMITED }

    private static final int HOLD = TextMod.ACTIONS.indexOf("hold");
    private static final int LIMIT = TextMod.ACTIONS.indexOf("limit");

    private final TextModerationService service;

    public ProfileTextGate(TextModerationService service) {
        this.service = service;
    }

    /**
     * @param surface {@code username}, {@code display_name} or {@code bio}
     * @param field   a label for the decision row's entity ref (e.g. {@code bio}, {@code location}); never the text
     * @throws ContentRejectedException when the text must not be saved
     */
    public Verdict check(UUID userId, String surface, String field, String text) {
        if (userId == null || text == null || text.isBlank()) return Verdict.CLEAN;
        Optional<TextModerationService.Verdict> v = service.decideField(userId, "USER", userId + ":" + field, surface, text);
        if (v.isEmpty() || !v.get().acting()) return Verdict.CLEAN;
        int rank = TextMod.ACTIONS.indexOf(v.get().action());
        boolean bio = surface.equals("bio") && field.equals("bio");
        if (rank >= LIMIT && rank < HOLD && bio) return Verdict.LIMITED;
        if (rank == HOLD && bio) return Verdict.LIMITED;
        if (rank >= LIMIT) throw refuse(v.get(), surface);
        return Verdict.CLEAN;
    }

    /**
     * A name from someone with no account yet (sign-up): word list only, no person on the decision, no appeal. Any limit, hold, block or escalate
     * refuses it with {@code mod.blockName}. Mode off or sign-up outside the rollout: always clean.
     *
     * @param ref a throwaway label for the decision row (the sign-up session id), never the text
     */
    public void checkAnonymousName(String surface, String ref, String text) {
        if (text == null || text.isBlank()) return;
        Optional<TextModerationService.Verdict> v = service.decideAnonymousName("SIGNUP", ref, surface, text);
        if (v.isEmpty() || !v.get().acting()) return;
        if (TextMod.ACTIONS.indexOf(v.get().action()) >= LIMIT) throw refuse(v.get(), surface);
    }

    private static ContentRejectedException refuse(TextModerationService.Verdict v, String surface) {
        boolean name = surface.equals("username") || surface.equals("display_name");
        String key = name ? ModerationMessages.KEY_BLOCK_NAME : ModerationMessages.KEY_BLOCK;
        String message = name ? ModerationMessages.TEXT_BLOCK_NAME_MSG : ModerationMessages.CONTENT_REJECTED_MSG;
        return new ContentRejectedException(message, ModerationMessages.CONTENT_REJECTED, key, v.decisionId(), v.appealable());
    }
}
