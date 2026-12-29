package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * When an account switches privacy, move its existing tagged posts/reels out of (→ PRIVATE) or into (→ PUBLIC) the
 * legacy usage/trending counters, after the switch commits and off the request thread
 * (docs/privacy/PRIVATE_ACCOUNTS.md §12). The new search engine's counts need no rebalance: they are computed at
 * read time with the private-account predicate.
 */
@Slf4j
@Component
public class TagCountPrivacyListener {

    private final ContentTagService tags;
    private final PostByAuthorRepository postsByAuthor;
    private final TaskExecutor taskExecutor;

    public TagCountPrivacyListener(@Lazy ContentTagService tags, @Lazy PostByAuthorRepository postsByAuthor,
                                   TaskExecutor taskExecutor) {
        this.tags = tags; this.postsByAuthor = postsByAuthor; this.taskExecutor = taskExecutor;
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onSwitch(AccountPrivacyService.PrivacySwitched e) {
        taskExecutor.execute(() -> {
            try { tags.rebalanceForPrivacySwitch(e.userId(), e.nowPrivate(), postsByAuthor); }
            catch (Exception ex) { log.warn("[PRIVACY] tag-count rebalance for {} failed: {}", e.userId(), ex.getMessage()); }
        });
    }
}
