package ak.dev.nibras.app.guest.events;

import java.util.UUID;

/**
 * "Something a guest may see just changed": publishes a purge event (RabbitMQ, queue {@code irc.queue.guest.purge}). The consumer clears the
 * projection ({@code guest_post_state.visible}) within seconds and asks the CDN to purge the {@code post:<id>} / {@code user:<id>} surrogate
 * keys (docs/guest/BRIEF.md 5.6). Every method is fire-and-forget: it runs after the surrounding transaction commits, never blocks the original
 * action and never throws. The views already hide an owner change on the very next request; the purge covers the CDN copy and the projection.
 */
public interface GuestVisibilityChangedPublisher {

    /** The owner's visibility changed: guest switch, search-engine switch, private account, suspension, disabled or locked, deletion, minor flag. */
    void guestVisibilityChanged(UUID userId);

    /** One post or reel was removed, hidden, archived, rejected, edited back into review, or its media changed state. */
    void postVisibilityChanged(UUID postId);

    /** A media file was held, rejected or approved: the posts that show it are re-checked. */
    void mediaAssetChanged(UUID assetId);
}
