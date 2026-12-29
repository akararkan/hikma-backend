package ak.dev.nibras.app.settings.data.erasure;

import java.util.Set;
import java.util.UUID;

/**
 * Account erasure across every subsystem (docs/privacy/ACCOUNT_ERASURE.md).
 *
 * <p>Two phases, both triggered by the existing account-deletion flows:</p>
 * <ul>
 *   <li>{@link Phase#DEACTIVATE} — at the START of a deletion (the 30-day grace begins, or an immediate self-delete): the
 *       person disappears from search, suggestions and live location at once. Reversible: cancelling the deletion lets the
 *       regular refresh / reconciliation jobs put them back.</li>
 *   <li>{@link Phase#ERASE} — at the PURGE (grace elapsed, admin "purge now", or immediate self-delete): personal data in the
 *       stores built for feed, media, moderation workflow, chat media and search is deleted or anonymized. Not reversible.</li>
 * </ul>
 *
 * <p>Each subsystem contributes one or more {@link Step} beans. Steps MUST be idempotent: the orchestrator retries a failed
 * step (and may re-run a finished one when a deletion is requested again), and two app instances may race on the same user.</p>
 */
public final class AccountErasure {

    private AccountErasure() { }

    public enum Phase { DEACTIVATE, ERASE }

    /** One subsystem's part of an erasure. Throw to signal a (retryable) failure; never swallow errors silently. */
    public interface Step {
        /** Stable name, stored with the step's status: {@code <subsystem>.<what>}, e.g. {@code feed.signals}. */
        String name();
        Phase phase();
        /** Deletes / anonymizes this user's data in this subsystem. Idempotent. */
        void run(UUID userId) throws Exception;
    }

    /** Published by the deletion flows; the orchestrator turns it into tracked, queued work after the transaction commits. */
    public record Requested(UUID userId, Set<Phase> phases, String reason) {
        public Requested {
            if (userId == null) throw new IllegalArgumentException("userId");
            phases = phases == null || phases.isEmpty() ? Set.of(Phase.DEACTIVATE, Phase.ERASE) : Set.copyOf(phases);
            reason = reason == null ? "unspecified" : reason;
        }
    }
}
