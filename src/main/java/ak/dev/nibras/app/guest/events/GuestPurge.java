package ak.dev.nibras.app.guest.events;

import java.util.UUID;

/** Null-safe, never-throwing calls for the hook points in other modules ({@code @Autowired(required = false)} publisher: absent in unit tests). */
public final class GuestPurge {

    private GuestPurge() { }

    public static void post(GuestVisibilityChangedPublisher p, UUID postId) {
        try { if (p != null) p.postVisibilityChanged(postId); } catch (Exception ignored) { /* never blocks the original action */ }
    }

    public static void user(GuestVisibilityChangedPublisher p, UUID userId) {
        try { if (p != null) p.guestVisibilityChanged(userId); } catch (Exception ignored) { /* never blocks the original action */ }
    }

    public static void asset(GuestVisibilityChangedPublisher p, UUID assetId) {
        try { if (p != null) p.mediaAssetChanged(assetId); } catch (Exception ignored) { /* never blocks the original action */ }
    }
}
