package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Account-level rule for reading anything an author put on their story shelf (stories, highlights): the author must
 * exist and not be suspended, there must be no block either way, and a PRIVATE account is for approved followers only.
 * The per-story audience (followers only, close friends, hidden-from) stays in {@code CassandraStoryService#canView}.
 *
 * <p>The author always reads their own shelf. Anything uncertain fails closed.</p>
 */
@Slf4j
@Component
public class StoryReadGate {

    private final UserRepository users;
    private final UserBlockRepository blocks;
    private PrivateAccounts privateAccounts = PrivateAccounts.NONE;

    public StoryReadGate(UserRepository users, UserBlockRepository blocks) {
        this.users = users;
        this.blocks = blocks;
    }

    @Autowired(required = false)
    public void setPrivateAccounts(@Lazy PrivateAccounts privateAccounts) {
        if (privateAccounts != null) this.privateAccounts = privateAccounts;
    }

    /** May {@code viewerId} (null = nobody signed in) read {@code authorId}'s shelf at all? */
    public boolean authorReadable(UUID authorId, UUID viewerId) {
        if (authorId == null) return false;
        if (authorId.equals(viewerId)) return true;
        try {
            User author = users.findActiveById(authorId).orElse(null);
            if (author == null || author.isSuspended()) return false;
            if (viewerId != null && blocks.isBlockedBetween(authorId, viewerId)) return false;
            return privateAccounts.canSee(viewerId, authorId);
        } catch (Exception e) {
            log.debug("[STORY] read gate failed closed: {}", e.getMessage());
            return false;
        }
    }
}
