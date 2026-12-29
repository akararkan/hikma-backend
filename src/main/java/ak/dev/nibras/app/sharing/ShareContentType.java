package ak.dev.nibras.app.sharing;

import java.util.Optional;

/** What can be shared (brief §10.1). */
public enum ShareContentType {
    POST, REEL, STORY, PROFILE, TAG;

    public static Optional<ShareContentType> parse(String raw) {
        if (raw == null) return Optional.empty();
        try { return Optional.of(valueOf(raw.trim().toUpperCase())); } catch (IllegalArgumentException e) { return Optional.empty(); }
    }
}
