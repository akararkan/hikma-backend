package ak.dev.nibras.app.media.video;

import java.util.UUID;

/** The queue message. Plain JSON, no Spring type header. The database is the truth; this is only the nudge to work on it. */
public record VideoJob(UUID videoId, String lane, int processingVersion, String configHash, int attempt) { }
