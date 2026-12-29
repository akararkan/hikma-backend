package ak.dev.nibras.app.post.story;

import java.util.UUID;

/** Lets {@code CassandraStoryService.canView} ask "did the author hide their stories from this person?" without a dependency cycle. */
public interface StoryAudienceGuard {
    boolean isHiddenFrom(UUID authorId, UUID viewerId);
}
