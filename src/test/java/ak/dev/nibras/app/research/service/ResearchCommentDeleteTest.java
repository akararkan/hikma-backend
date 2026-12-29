package ak.dev.nibras.app.research.service;

import ak.dev.nibras.app.common.cache.CounterCache;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.research.entity.Research;
import ak.dev.nibras.app.research.entity.ResearchComment;
import ak.dev.nibras.app.research.realtime.ResearchRealtimeBroadcaster;
import ak.dev.nibras.app.research.repository.ResearchCommentReactionRepository;
import ak.dev.nibras.app.research.repository.ResearchCommentRepository;
import ak.dev.nibras.app.research.repository.ResearchRepository;
import ak.dev.nibras.app.research.service.impl.ResearchServiceImpl;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Deleting a top-level research comment takes its replies with it: the thread only lists live top-level rows, so the
 * replies would otherwise be unreachable yet still counted in the paper's commentCount.
 */
@ExtendWith(MockitoExtension.class)
class ResearchCommentDeleteTest {

    @Mock private ResearchRepository researchRepo;
    @Mock private ResearchCommentRepository commentRepo;
    @Mock private ResearchCommentReactionRepository commentReactionRepo;
    @Mock private UserRepository userRepo;
    @Mock private CounterCache counterCache;
    @Mock private ResearchRealtimeBroadcaster researchRealtime;

    @InjectMocks private ResearchServiceImpl service;

    final UUID researchId = UUID.randomUUID(), commentId = UUID.randomUUID();
    User author;
    ResearchComment comment;

    @BeforeEach
    void setUp() {
        author = User.builder().id(UUID.randomUUID()).email("a@test").build();
        comment = ResearchComment.builder().id(commentId).researchId(researchId).user(author).content("top").build();
        when(commentRepo.findById(commentId)).thenReturn(Optional.of(comment));
        lenient().when(researchRepo.findById(researchId)).thenReturn(Optional.of(Research.builder().id(researchId).researcher(author).build()));
    }

    private ResearchComment reply(ModerationStatus status, LocalDateTime deletedAt) {
        return ResearchComment.builder().id(UUID.randomUUID()).researchId(researchId).parentId(commentId)
                .user(author).content("re").moderationStatus(status).deletedAt(deletedAt).build();
    }

    @Test
    @DisplayName("a deleted top-level comment soft-deletes its live replies and uncounts the ones that were counted")
    void repliesGoWithTheirParent() {
        ResearchComment live = reply(null, null), approved = reply(ModerationStatus.APPROVED, null),
                held = reply(ModerationStatus.PENDING, null), alreadyGone = reply(null, LocalDateTime.now());
        when(commentRepo.findRepliesOf(new UUID[]{commentId})).thenReturn(List.of(live, approved, held, alreadyGone));

        service.deleteComment(researchId, commentId, author.getId());

        ArgumentCaptor<UUID[]> ids = ArgumentCaptor.forClass(UUID[].class);
        verify(commentRepo).softDeleteReplies(ids.capture(), any(LocalDateTime.class));
        assertThat(ids.getValue()).containsExactlyInAnyOrder(live.getId(), approved.getId(), held.getId());
        verify(commentReactionRepo).deleteAllByCommentId(live.getId());
        verify(commentReactionRepo, never()).deleteAllByCommentId(alreadyGone.getId());
        // the parent (1) + the two counted replies; the held reply was never in the count
        verify(researchRepo).adjustCommentCount(researchId, -3);
    }

    @Test
    @DisplayName("a comment without replies still subtracts exactly one")
    void noReplies() {
        when(commentRepo.findRepliesOf(new UUID[]{commentId})).thenReturn(List.of());
        service.deleteComment(researchId, commentId, author.getId());
        verify(commentRepo, never()).softDeleteReplies(any(), any());
        verify(researchRepo).adjustCommentCount(researchId, -1);
    }

    @Test
    @DisplayName("deleting a reply never touches other replies")
    void deletingAReply() {
        comment.setParentId(UUID.randomUUID());
        service.deleteComment(researchId, commentId, author.getId());
        verify(commentRepo, never()).findRepliesOf(any());
        verify(researchRepo).adjustCommentCount(researchId, -1);
    }
}
