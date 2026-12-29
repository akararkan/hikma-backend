package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.post.cassandra.service.FeedTimelineService;
import ak.dev.nibras.app.post.cassandra.service.FriendSuggestionService;
import ak.dev.nibras.app.user.search.service.UserSearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * What a new follow edge triggers besides the row itself — the same work {@code UserSocialServiceImpl.follow} does:
 * backfill the author's recent posts into the follower's timeline, refresh the people-search popularity signal and
 * the "people you may know" suggestions. Best effort; a failure never undoes the approval.
 */
@Slf4j
@Component
public class FollowSideEffects {

    private final FeedTimelineService timeline;
    private final UserSearchService userSearch;
    private final FriendSuggestionService suggestions;

    public FollowSideEffects(@Lazy FeedTimelineService timeline, @Lazy UserSearchService userSearch,
                             @Lazy FriendSuggestionService suggestions) {
        this.timeline = timeline; this.userSearch = userSearch; this.suggestions = suggestions;
    }

    public void afterFollow(UUID follower, UUID author) {
        run("backfill", () -> timeline.backfillFollowerFeed(follower, author));
        run("index", () -> userSearch.indexAsync(author));
        run("suggestions", () -> suggestions.recomputeFor(follower));
    }

    public void afterUnfollow(UUID follower, UUID author) {
        run("index", () -> userSearch.indexAsync(author));
        run("suggestions", () -> suggestions.recomputeFor(follower));
    }

    private static void run(String what, Runnable r) {
        try { r.run(); } catch (Exception e) { log.debug("[PRIVACY] follow side effect {} skipped: {}", what, e.getMessage()); }
    }
}
