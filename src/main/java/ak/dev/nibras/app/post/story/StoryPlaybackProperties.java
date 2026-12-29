package ak.dev.nibras.app.post.story;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** {@code nibras.stories.*} — how long each story item plays and the tray limits (docs/stories/STORY_PLAYBACK.md §9). */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "nibras.stories")
public class StoryPlaybackProperties {
    /** Photos, text cards and linked cards play this long. */
    private int imageDurationMs = 5_000;
    private int videoMinMs = 3_000;
    private int videoMaxMs = 60_000;
    /** The tray shows at most this many authors (own entry excluded). */
    private int trayMaxAuthors = 300;
    private int seenBatchMax = 50;
    /** Index stories created before the tray index existed (one background pass at startup). */
    private boolean backfillOnStart = true;
    /** Number of buckets of the active-authors index (partitions of {@code story_active_authors}). */
    private int indexBuckets = 16;
}
