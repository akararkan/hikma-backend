package ak.dev.nibras.app.research.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.research.entity.ResearchComment;
import ak.dev.nibras.app.research.repository.ResearchCommentRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Relations of loaded comments — the author, and for top-level comments their
 * direct replies. Read on first use, for the whole result set in one query.
 */
@Component
public class ResearchCommentHydrator implements AggregateHydrator<ResearchComment> {

    private final ResearchCommentRepository comments;
    private final UserRepository users;

    public ResearchCommentHydrator(@Lazy ResearchCommentRepository comments, UserRepository users) {
        this.comments = comments;
        this.users = users;
    }

    @Override
    public Class<ResearchComment> type() {
        return ResearchComment.class;
    }

    @Override
    public void hydrate(Collection<ResearchComment> loaded) {
        LazyRelations<ResearchComment> lazy = new LazyRelations<>(loaded, this::load);
        loaded.forEach(c -> c.lazy(lazy));
    }

    private void load(int relation, List<ResearchComment> batch) {
        switch (relation) {
            case ResearchComment.REL_USER -> {
                Map<UUID, User> authors = users.findAllById(batch.stream()
                                .map(ResearchComment::getUserId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
                batch.forEach(c -> c.fillUser(authors.get(c.getUserId())));
            }
            case ResearchComment.REL_REPLIES -> {
                List<UUID> topLevelIds = batch.stream()
                        .filter(ResearchComment::isTopLevel).map(ResearchComment::getId).toList();
                List<ResearchComment> replies = topLevelIds.isEmpty()
                        ? List.of()
                        : comments.findRepliesOf(Sql.uuids(topLevelIds));
                if (!replies.isEmpty()) hydrate(replies);      // the replies are a result set of their own
                Map<UUID, List<ResearchComment>> byParent = replies.stream()
                        .collect(Collectors.groupingBy(ResearchComment::getParentId));
                batch.forEach(c -> c.fillReplies(new ArrayList<>(byParent.getOrDefault(c.getId(), List.of()))));
            }
            default -> throw new IllegalArgumentException("Unknown ResearchComment relation " + relation);
        }
    }
}
