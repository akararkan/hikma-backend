package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Comment edit / reply / delete guards: a missing comment is a 404 (it used to be a 400 ILLEGAL_ARGUMENT), a blank edit
 * is refused instead of wiping the comment, and nothing is written into the thread of a deleted post.
 */
class CassandraCommentServiceEditDeleteTest {

    final UUID postId = UUID.randomUUID(), commentId = UUID.randomUUID(), author = UUID.randomUUID();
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
                .postId(postId).authorId(author).createdAt(Instant.now()).reply(false).build()));
    }

    @Test
    void aMissingCommentIsNotFound() {
        UUID missing = UUID.randomUUID();
        assertThrows(ResourceNotFoundException.class, () -> service.editComment(missing, author, "x"));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteComment(missing, author));
        assertThrows(ResourceNotFoundException.class, () -> service.replyTo(missing, author, "x", null));
    }

    @Test
    void aBlankOrOverlongEditIsRefusedAndTheCommentKeepsItsText() {
        BadRequestException blank = assertThrows(BadRequestException.class, () -> service.editComment(commentId, author, "   "));
        assertEquals("COMMENT_EMPTY", blank.getErrorCode());
        assertThrows(BadRequestException.class, () -> service.editComment(commentId, author, null));
        BadRequestException tooLong = assertThrows(BadRequestException.class,
                () -> service.editComment(commentId, author, "a".repeat(CassandraCommentService.MAX_EDIT_LENGTH + 1)));
        assertEquals("COMMENT_TOO_LONG", tooLong.getErrorCode());
        verify(comments, never()).editText(any(), any(), any(), any());
        verifyNoInteractions(moderation);
    }

    @Test
    void theThreadOfADeletedPostTakesNoEditReplyOrDelete() {
        post.setStatus(CassandraPostService.DELETED);
        assertThrows(ResourceNotFoundException.class, () -> service.editComment(commentId, author, "new"));
        assertThrows(ResourceNotFoundException.class, () -> service.replyTo(commentId, author, "hi", null));
        assertThrows(ResourceNotFoundException.class, () -> service.deleteComment(commentId, author));
        verify(comments, never()).editText(any(), any(), any(), any());
        verify(comments, never()).hardDelete(any(), any(), any());
        verifyNoInteractions(moderation);
    }
}
