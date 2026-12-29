package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Edit / delete own posts, Wave 2 (n): a comment is edited and deleted by its author alone, an edit stamps edited_at, a thread is frozen or evidence. */
class CassandraCommentOwnerRulesTest {

    final UUID postId = UUID.randomUUID(), commentId = UUID.randomUUID(), author = UUID.randomUUID(), stranger = UUID.randomUUID();
    final Instant created = Instant.parse("2026-12-20T10:00:00Z");
    CassandraCommentService service;
    CommentLookupRepository lookup = mock(CommentLookupRepository.class);
    PostByIdRepository posts = mock(PostByIdRepository.class);
    CommentByPostRepository comments = mock(CommentByPostRepository.class);
    ContentModerationService moderation = mock(ContentModerationService.class);
    PostByIdEntity post;

    @BeforeEach
    void wire() {
        service = mock(CassandraCommentService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "lookupRepo", lookup);
        ReflectionTestUtils.setField(service, "postRepo", posts);
        ReflectionTestUtils.setField(service, "commentRepo", comments);
        ReflectionTestUtils.setField(service, "replyRepo", mock(ReplyByCommentRepository.class));
        ReflectionTestUtils.setField(service, "contentModeration", moderation);
        post = PostByIdEntity.builder().id(postId).authorId(UUID.randomUUID()).status("PUBLISHED").build();
        when(posts.findById(postId)).thenReturn(Optional.of(post));
        when(lookup.findById(commentId)).thenReturn(Optional.of(CommentLookupEntity.builder().commentId(commentId)
                .postId(postId).authorId(author).createdAt(created).reply(false).build()));
        when(comments.findRow(postId, created, commentId)).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(commentId).textContent("old").build()));
        when(moderation.submitOrThrow(any())).thenReturn(ModerationOutcome.passthrough("DISABLED"));
    }

    @Test
    void anEditByTheAuthorStampsEditedAtOnTheRowAndItsLookup() {
        try { service.editComment(commentId, author, "new words"); } catch (RuntimeException ignored) { /* the broadcast needs infrastructure */ }
        verify(comments).editText(eq(postId), eq(created), eq(commentId), eq("new words"));
        verify(comments).setEditedAt(eq(postId), eq(created), eq(commentId), any(Instant.class));
        verify(lookup).save(argThat(m -> m.getEditedAt() != null));
    }

    @Test
    void aStrangerCannotEditOrDeleteAndNothingIsWritten() {
        assertThrows(RuntimeException.class, () -> service.editComment(commentId, stranger, "hacked"));
        assertThrows(RuntimeException.class, () -> service.deleteComment(commentId, stranger));
        verify(comments, never()).editText(any(), any(), any(), any());
        verify(comments, never()).hardDelete(any(), any(), any());
    }

    @Test
    void theirOwnPostsAuthorCannotEditSomeoneElsesCommentEither() {
        assertThrows(RuntimeException.class, () -> service.editComment(commentId, post.getAuthorId(), "no"));
        verify(comments, never()).editText(any(), any(), any(), any());
    }

    @Test
    void underARemovedPostTheAuthorCannotDeleteOrEditTheirComment() {
        post.setStatus("REMOVED");
        assertThrows(ForbiddenException.class, () -> service.deleteComment(commentId, author));
        assertThrows(ForbiddenException.class, () -> service.editComment(commentId, author, "late edit"));
        verify(comments, never()).hardDelete(any(), any(), any());
        verify(comments, never()).editText(any(), any(), any(), any());
    }

    @Test
    void underADeletedPostTheThreadIsFrozen() {
        post.setStatus("DELETED");
        assertThrows(ResourceNotFoundException.class, () -> service.deleteComment(commentId, author));
        assertThrows(ResourceNotFoundException.class, () -> service.editComment(commentId, author, "x"));
        verify(comments, never()).hardDelete(any(), any(), any());
        assertNotNull(post);
    }
}
