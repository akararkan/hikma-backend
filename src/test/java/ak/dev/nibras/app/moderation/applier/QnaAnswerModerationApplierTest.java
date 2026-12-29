package ak.dev.nibras.app.moderation.applier;

import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.qna.entity.QuestionAnswer;
import ak.dev.nibras.app.qna.repository.QuestionAnswerRepository;
import ak.dev.nibras.app.qna.repository.QuestionRepository;
import ak.dev.nibras.app.qna.search.service.AnswerSearchService;
import ak.dev.nibras.app.qna.service.QuestionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * A published answer rejected after the fact unwinds the question exactly like deleting it does: the count drops and an
 * ANSWERED question with no answers left goes back to OPEN (the old code dropped the count but left it "answered").
 */
class QnaAnswerModerationApplierTest {

    @SuppressWarnings("unchecked")
    private final ObjectProvider<QuestionService> questionService = mock(ObjectProvider.class);
    private final QuestionAnswerRepository answers = mock(QuestionAnswerRepository.class);
    private final QuestionRepository questions = mock(QuestionRepository.class);
    private final QnaAnswerModerationApplier applier =
            new QnaAnswerModerationApplier(answers, questions, mock(AnswerSearchService.class), mock(CounterCache.class), questionService);

    private ModerationCase caseFor(QuestionAnswer a) {
        when(answers.findById(a.getId())).thenReturn(Optional.of(a));
        return ModerationCase.builder().entityRef(a.getId().toString()).build();
    }

    private QuestionAnswer answer(UUID parent, LocalDateTime publishedAt) {
        return QuestionAnswer.builder().id(UUID.randomUUID()).questionId(UUID.randomUUID()).parentAnswerId(parent).publishedAt(publishedAt).build();
    }

    @Test
    void rejectingAPublishedTopLevelAnswerDropsTheCountAndRevertsAnsweredToOpen() {
        QuestionAnswer a = answer(null, LocalDateTime.now());
        applier.onRejected(caseFor(a));
        var order = inOrder(questions);
        order.verify(questions).adjustAnswerCount(a.getQuestionId(), -1);
        order.verify(questions).revertToOpenIfNoAnswers(a.getQuestionId());
    }

    @Test
    void rejectingAReplyOrAnAnswerThatWasNeverPublishedLeavesTheQuestionAlone() {
        QuestionAnswer reply = answer(UUID.randomUUID(), LocalDateTime.now());
        applier.onRejected(caseFor(reply));
        QuestionAnswer held = answer(null, null);
        applier.onRejected(caseFor(held));
        verify(questions, never()).adjustAnswerCount(any(), anyLong());
        verify(questions, never()).revertToOpenIfNoAnswers(any());
    }
}
