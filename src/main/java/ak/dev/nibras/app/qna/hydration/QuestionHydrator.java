package ak.dev.nibras.app.qna.hydration;

import java.util.List;
import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Relations of loaded questions — the author and the tag names. Read on first
 * use, for the whole result set in one query.
 */
@Component
public class QuestionHydrator implements AggregateHydrator<Question> {

    private final QuestionRepository questions;
    private final UserRepository users;

    public QuestionHydrator(@Lazy QuestionRepository questions, UserRepository users) {
        this.questions = questions;
        this.users = users;
    }

    @Override
    public Class<Question> type() {
        return Question.class;
    }

    @Override
    public void hydrate(Collection<Question> loaded) {
        LazyRelations<Question> lazy = new LazyRelations<>(loaded, this::load);
        loaded.forEach(q -> q.lazy(lazy));
    }

    private void load(int relation, List<Question> batch) {
        switch (relation) {
            case Question.REL_AUTHOR -> {
                Map<UUID, User> authors = users.findAllById(batch.stream()
                                .map(Question::getAuthorId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
                batch.forEach(q -> q.fillAuthor(authors.get(q.getAuthorId())));
            }
            case Question.REL_TAGS -> {
                Map<UUID, Set<String>> tags = new HashMap<>();
                for (Object[] row : questions.findTagRows(Sql.uuids(batch.stream().map(Question::getId).toList()))) {
                    tags.computeIfAbsent((UUID) row[0], id -> new LinkedHashSet<>()).add((String) row[1]);
                }
                batch.forEach(q -> q.fillTags(tags.getOrDefault(q.getId(), new LinkedHashSet<>())));
            }
            default -> throw new IllegalArgumentException("Unknown Question relation " + relation);
        }
    }
}
