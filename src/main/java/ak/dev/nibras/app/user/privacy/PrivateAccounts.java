package ak.dev.nibras.app.user.privacy;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The one question every content path asks (docs/privacy/PRIVATE_ACCOUNTS.md §2): may this viewer see content
 * owned by these people? Only PRIVATE accounts hide anything; public accounts are never affected, so with no private
 * accounts every call is a cheap no-op.
 *
 * <p>Owners always see their own content. An approved follower sees it. Everyone else (including anonymous viewers)
 * does not. Blocks are NOT decided here — every caller already applies its own block rules first.</p>
 */
public interface PrivateAccounts {

    boolean isPrivate(UUID userId);

    /** Which of {@code ids} are private accounts. */
    Set<UUID> privateAmong(Collection<UUID> ids);

    /** Of {@code owners}, the ones whose content {@code viewer} may NOT see. Empty when nothing is hidden. */
    Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners);

    default boolean canSee(UUID viewer, UUID owner) {
        return owner == null || !hiddenFor(viewer, List.of(owner)).contains(owner);
    }

    /** Nothing is private: the default for code paths built without the privacy module (unit tests). */
    PrivateAccounts NONE = new PrivateAccounts() {
        @Override public boolean isPrivate(UUID userId) { return false; }
        @Override public Set<UUID> privateAmong(Collection<UUID> ids) { return Set.of(); }
        @Override public Set<UUID> hiddenFor(UUID viewer, Collection<UUID> owners) { return Set.of(); }
    };
}
