package ak.dev.nibras.app.qna.hydration;

import ak.dev.nibras.app.common.jdbc.hydration.LazyRelations;
import ak.dev.nibras.app.common.jdbc.Sql;
import ak.dev.nibras.app.common.jdbc.hydration.AggregateHydrator;
import ak.dev.nibras.app.qna.entity.AnswerAttachment;
import ak.dev.nibras.app.qna.entity.AnswerSource;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.repository.AnswerAttachmentRepository;
import ak.dev.nibras.app.qna.repository.AnswerSourceRepository;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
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
 * Relations of loaded answers — author, the question answered, attachments,
 * sources and direct replies. Read on first use, for the whole result set in
 * one query.
 */
@Component
public class QuestionAnswerHydrator implements AggregateHydrator<QuestionAnswer> {

    private final QuestionAnswerRepository answers;
    private final QuestionRepository questions;
    private final AnswerAttachmentRepository attachments;
    private final AnswerSourceRepository sources;
    private final UserRepository users;

    public QuestionAnswerHydrator(@Lazy QuestionAnswerRepository answers, QuestionRepository questions,
                                  AnswerAttachmentRepository attachments, AnswerSourceRepository sources,
                                  UserRepository users) {
        this.answers = answers;
        this.questions = questions;
        this.attachments = attachments;
        this.sources = sources;
        this.users = users;
    }

    @Override
    public Class<QuestionAnswer> type() {
        return QuestionAnswer.class;
    }

    @Override
    public void hydrate(Collection<QuestionAnswer> loaded) {
        LazyRelations<QuestionAnswer> lazy = new LazyRelations<>(loaded, this::load);
        loaded.forEach(a -> a.lazy(lazy));
    }

    private void load(int relation, List<QuestionAnswer> batch) {
        UUID[] ids = Sql.uuids(batch.stream().map(QuestionAnswer::getId).toList());
        switch (relation) {
            case QuestionAnswer.REL_AUTHOR -> {
                Map<UUID, User> authors = users.findAllById(batch.stream()
                                .map(QuestionAnswer::getAuthorId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
                batch.forEach(a -> a.fillAuthor(authors.get(a.getAuthorId())));
            }
            case QuestionAnswer.REL_QUESTION -> {
                Map<UUID, Question> byId = questions.findAllById(batch.stream()
                                .map(QuestionAnswer::getQuestionId).filter(Objects::nonNull).distinct().toList())
                        .stream().collect(Collectors.toMap(Question::getId, q -> q, (a, b) -> a));
                batch.forEach(a -> a.fillQuestion(byId.get(a.getQuestionId())));
            }
            case QuestionAnswer.REL_ATTACHMENTS -> {
                Map<UUID, List<AnswerAttachment>> byAnswer = attachments.findByAnswerIds(ids).stream()
                        .collect(Collectors.groupingBy(AnswerAttachment::getAnswerId));
                batch.forEach(a -> a.fillAttachments(new ArrayList<>(byAnswer.getOrDefault(a.getId(), List.of()))));
            }
            case QuestionAnswer.REL_SOURCES -> {
                Map<UUID, List<AnswerSource>> byAnswer = sources.findByAnswerIds(ids).stream()
                        .collect(Collectors.groupingBy(AnswerSource::getAnswerId));
                batch.forEach(a -> a.fillSources(new ArrayList<>(byAnswer.getOrDefault(a.getId(), List.of()))));
            }
            case QuestionAnswer.REL_REPLIES -> {
                List<QuestionAnswer> replies = answers.findRepliesOf(ids);
                if (!replies.isEmpty()) hydrate(replies);      // the replies are a result set of their own
                Map<UUID, List<QuestionAnswer>> byParent = replies.stream()
                        .collect(Collectors.groupingBy(QuestionAnswer::getParentAnswerId));
                batch.forEach(a -> a.fillReplies(new ArrayList<>(byParent.getOrDefault(a.getId(), List.of()))));
            }
            default -> throw new IllegalArgumentException("Unknown QuestionAnswer relation " + relation);
        }
    }
}
