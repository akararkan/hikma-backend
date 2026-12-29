package ak.dev.nibras.app.qna.mapper;

import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.qna.dto.response.QuestionResponse;
import ak.dev.nibras.app.qna.entity.Question;
import ak.dev.nibras.app.qna.enums.QuestionStatus;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;

import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression: a question that already has answers (status ANSWERED) must still report that it accepts new answers.
 * There are no accepted answers any more, so ANSWERED only means "has at least one answer"; the clients trust this
 * flag and used to show "Answering is closed" on every answered question. Only CLOSED / ARCHIVED, a locked thread or
 * the per-question cap may turn it off — the same rule the answer-create guard enforces.
 */
class QuestionMapperAcceptsAnswersTest {

    private static QuestionMapper mapper() {
        CounterCache counters = Mockito.mock(CounterCache.class);
        Mockito.when(counters.getOr(Mockito.any(), Mockito.any(), Mockito.anyString(), Mockito.any()))
                .thenAnswer(inv -> ((LongSupplier) inv.getArgument(3)).getAsLong());
        return new QuestionMapper(counters, Mockito.mock(MediaVariantHydrator.class));
    }

    private static Question question(QuestionStatus status, boolean locked, Integer max, long answers) {
        User author = new User();
        author.setId(UUID.randomUUID());
        author.setUsername("asker");
        Question q = new Question();
        q.setId(UUID.randomUUID());
        q.setAuthor(author);
        q.setTitle("A question");
        q.setBody("Body");
        q.setStatus(status);
        q.setAnswersLocked(locked);
        q.setMaxAnswers(max);
        q.setAnswerCount(answers);
        return q;
    }

    @ParameterizedTest(name = "{0}, locked={1}, max={2}, answers={3} -> accepts={4}")
    @DisplayName("acceptsNewAnswers follows status, lock and cap — ANSWERED stays open")
    @CsvSource({
            "OPEN,     false, ,  0, true",
            "ANSWERED, false, ,  2, true",
            "ANSWERED, false, 5, 2, true",
            "ANSWERED, false, 2, 2, false",
            "ANSWERED, true,  ,  2, false",
            "CLOSED,   false, ,  2, false",
            "ARCHIVED, false, ,  2, false",
    })
    void acceptsNewAnswers(QuestionStatus status, boolean locked, Integer max, long answers, boolean expected) {
        QuestionResponse r = mapper().toQuestionResponse(question(status, locked, max, answers), false, null, List.of());
        assertThat(r.acceptsNewAnswers()).isEqualTo(expected);
    }
}
