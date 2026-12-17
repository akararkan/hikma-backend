package ak.dev.nibras.app.research.hydration;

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
 * Completes loaded comments: the direct replies of every top-level comment and
 * the author of each comment and reply — two queries for the whole result set.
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
        List<UUID> topLevelIds = loaded.stream()
                .filter(ResearchComment::isTopLevel).map(ResearchComment::getId).toList();
        List<ResearchComment> replies = topLevelIds.isEmpty()
                ? List.of()
                : comments.findRepliesOf(Sql.uuids(topLevelIds));
        Map<UUID, List<ResearchComment>> repliesByParent = replies.stream()
                .collect(Collectors.groupingBy(ResearchComment::getParentId));

        List<ResearchComment> all = new ArrayList<>(loaded);
        all.addAll(replies);
        Map<UUID, User> authors = users.findAllById(all.stream()
                        .map(ResearchComment::getUserId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));

        for (ResearchComment comment : all) {
            comment.setUser(authors.get(comment.getUserId()));
        }
        for (ResearchComment comment : loaded) {
            comment.setReplies(new ArrayList<>(repliesByParent.getOrDefault(comment.getId(), List.of())));
        }
    }
}
