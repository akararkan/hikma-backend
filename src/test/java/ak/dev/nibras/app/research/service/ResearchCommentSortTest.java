package ak.dev.nibras.app.research.service;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.repository.ResearchCommentReactionRepository;
import ak.dev.nibras.app.research.repository.ResearchCommentRepository;
import ak.dev.nibras.app.research.repository.ResearchRepository;
import ak.dev.nibras.app.research.service.impl.ResearchServiceImpl;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * GET /researches/{id}/comments?sort=: each order reads through its own query, a reader and the paper's owner keep
 * their separate visibility rules in every order, and an unknown order is refused before anything is read.
 */
@ExtendWith(MockitoExtension.class)
class ResearchCommentSortTest {

    @Mock private ResearchRepository researchRepo;
    @Mock private ResearchCommentRepository commentRepo;
    @Mock private ResearchCommentReactionRepository commentReactionRepo;

    @InjectMocks private ResearchServiceImpl service;

    final UUID paper = UUID.randomUUID(), reader = UUID.randomUUID(), owner = UUID.randomUUID();
    final Pageable page = PageRequest.of(0, 20);

    private void paperOwnedBy(UUID id) {
        User u = new User();
        u.setId(id);
        Research r = new Research();
        r.setResearcher(u);
        when(researchRepo.findByIdAndDeletedAtIsNull(paper)).thenReturn(Optional.of(r));
    }

    @Test void noSortAndNewestReadNewestFirst() {
        when(commentRepo.findVisibleTopLevel(paper, null, page)).thenReturn(Page.empty());
        service.getComments(paper, page, null);
        service.getComments(paper, page, null, null);
        service.getComments(paper, page, null, " ");
        service.getComments(paper, page, null, "Newest");
        verify(commentRepo, org.mockito.Mockito.times(4)).findVisibleTopLevel(paper, null, page);
        verifyNoMoreInteractions(commentRepo);
    }

    @Test void aReaderGetsTheVisibleRowsInTheChosenOrder() {
        paperOwnedBy(owner);
        when(commentRepo.findVisibleTopLevelOldest(paper, reader, page)).thenReturn(Page.empty());
        when(commentRepo.findVisibleTopLevelRelevant(paper, reader, page)).thenReturn(Page.empty());
        service.getComments(paper, page, reader, "oldest");
        service.getComments(paper, page, reader, "RELEVANT");
        verify(commentRepo).findVisibleTopLevelOldest(paper, reader, page);
        verify(commentRepo).findVisibleTopLevelRelevant(paper, reader, page);
        verifyNoMoreInteractions(commentRepo);
    }

    @Test void theOwnerGetsEveryRowInTheChosenOrder() {
        paperOwnedBy(owner);
        when(commentRepo.findTopLevelOldest(paper, page)).thenReturn(Page.empty());
        when(commentRepo.findTopLevelRelevant(paper, page)).thenReturn(Page.empty());
        service.getComments(paper, page, owner, "oldest");
        service.getComments(paper, page, owner, "relevant");
        verify(commentRepo).findTopLevelOldest(paper, page);
        verify(commentRepo).findTopLevelRelevant(paper, page);
        verifyNoMoreInteractions(commentRepo);
    }

    @Test void anUnknownSortIsRefusedBeforeAnyRead() {
        assertThatThrownBy(() -> service.getComments(paper, page, reader, "top"))
                .isInstanceOf(BadRequestException.class);
        verifyNoInteractions(commentRepo, researchRepo);
    }

    @Test void theRelevantQueriesOrderByTheSharedScoreWithAStableTieBreak() throws Exception {
        for (String name : new String[] { "findVisibleTopLevelRowsRelevant", "findTopLevelRowsRelevant",
                "findVisibleTopLevelRowsOldest", "findTopLevelRowsOldest" }) {
            String sql = java.util.Arrays.stream(ResearchCommentRepository.class.getMethods())
                    .filter(m -> m.getName().equals(name)).findFirst().orElseThrow()
                    .getAnnotation(org.springframework.data.jdbc.repository.query.Query.class).value();
            assertThat(sql).contains("c.deleted_at IS NULL").contains("c.parent_id IS NULL")
                    .contains("LIMIT :limit OFFSET :offset");
            if (name.endsWith("Relevant")) assertThat(sql).contains("LN(1 +").contains("DESC, c.created_at DESC, c.id DESC");
            else assertThat(sql).contains("ORDER BY c.created_at ASC, c.id ASC");
            assertThat(sql.contains("c.is_hidden = false")).isEqualTo(name.startsWith("findVisible"));
        }
    }
}
