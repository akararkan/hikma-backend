package ak.dev.nibras.app.qna.hydration;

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
 * Completes loaded answers: author, the question answered, attachments, sources
 * and direct replies — one query per relation for the whole result set.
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
        UUID[] ids = Sql.uuids(loaded.stream().map(QuestionAnswer::getId).toList());

        List<QuestionAnswer> replies = answers.findRepliesOf(ids);
        Map<UUID, List<QuestionAnswer>> repliesByParent = replies.stream()
                .collect(Collectors.groupingBy(QuestionAnswer::getParentAnswerId));

        List<QuestionAnswer> all = new ArrayList<>(loaded);
        all.addAll(replies);
        Map<UUID, User> authors = users.findAllById(all.stream()
                        .map(QuestionAnswer::getAuthorId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(User::getId, u -> u, (a, b) -> a));
        Map<UUID, Question> questionById = questions.findAllById(loaded.stream()
                        .map(QuestionAnswer::getQuestionId).filter(Objects::nonNull).distinct().toList())
                .stream().collect(Collectors.toMap(Question::getId, q -> q, (a, b) -> a));
        Map<UUID, List<AnswerAttachment>> attachmentsByAnswer = attachments.findByAnswerIds(ids).stream()
                .collect(Collectors.groupingBy(AnswerAttachment::getAnswerId));
        Map<UUID, List<AnswerSource>> sourcesByAnswer = sources.findByAnswerIds(ids).stream()
                .collect(Collectors.groupingBy(AnswerSource::getAnswerId));

        for (QuestionAnswer answer : all) {
            answer.setAuthor(authors.get(answer.getAuthorId()));
        }
        for (QuestionAnswer answer : loaded) {
            UUID id = answer.getId();
            answer.setQuestion(questionById.get(answer.getQuestionId()));
            answer.setAttachments(new ArrayList<>(attachmentsByAnswer.getOrDefault(id, List.of())));
            answer.setSources(new ArrayList<>(sourcesByAnswer.getOrDefault(id, List.of())));
            answer.setReplies(new ArrayList<>(repliesByParent.getOrDefault(id, List.of())));
        }
    }
}
