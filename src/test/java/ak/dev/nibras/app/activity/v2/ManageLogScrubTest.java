package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.post.cassandra.entity.*;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.CassandraCommentService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.cassandra.service.CassandraReactionService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * AC8: no text and no id list in the logs of the manage code, at any level, on success and on every failure path. The services under
 * it are mocks, so this checks what THIS code logs; the lines of the existing single-item services are a separate matter (see report).
 */
class ManageLogScrubTest {

    static final String SECRET = "my-private-comment-text-7741";
    final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Level before;
    final UUID me = UUID.randomUUID();

    @BeforeEach void capture() { before = root.getLevel(); root.setLevel(Level.TRACE); logs.start(); root.addAppender(logs); }
    @AfterEach void release() { root.detachAppender(logs); root.setLevel(before); }

    private String everythingLogged() {
        StringBuilder sb = new StringBuilder();
        for (ILoggingEvent e : logs.list) {
            if (!e.getLoggerName().startsWith("ak.dev.nibras.app.activity.v2.Manage")) continue;
            sb.append(e.getFormattedMessage()).append('\n');
            if (e.getThrowableProxy() != null) sb.append(e.getThrowableProxy().getMessage()).append('\n');
        }
        return sb.toString();
    }

    @Test void bulkAndListCodeLogCountsAndActionNamesOnly() {
        CassandraPostService posts = mock(CassandraPostService.class);
        CassandraCommentService commentService = mock(CassandraCommentService.class);
        CommentLookupRepository lookups = mock(CommentLookupRepository.class);
        CommentByPostRepository comments = mock(CommentByPostRepository.class);
        ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
        CassandraReactionService reactions = mock(CassandraReactionService.class);
        ManageBulkService bulk = new ManageBulkService(posts, mock(CassandraStoryService.class), commentService, reactions, lookups, comments, replies,
                mock(CommentByAuthorRepository.class), mock(ReactionByPostRepository.class), mock(ReactionByUserRepository.class),
                mock(ActivityLikesPageRepository.class), mock(CommentReactionRepository.class), mock(CommentReactionByUserRepository.class),
                mock(StoryLookupRepository.class), mock(ActivityContentResolver.class), mock(ActivityRedisState.class));

        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), post = UUID.randomUUID();
        // every failure path, each with an exception that carries text and ids in its message
        when(posts.deletePost(eq(a), any())).thenThrow(new IllegalStateException(SECRET + a));
        when(posts.deletePost(eq(b), any())).thenThrow(new ak.dev.nibras.app.common.exception.ForbiddenException(SECRET + b, "X"));
        when(posts.deletePost(eq(c), any())).thenReturn(CassandraPostService.DeleteOutcome.DELETED);
        bulk.deletePosts(me, List.of(a.toString(), b.toString(), c.toString()));
        bulk.restorePosts(me, List.of(a.toString()));

        CommentLookupEntity l = CommentLookupEntity.builder().commentId(a).authorId(me).postId(post).createdAt(Instant.now()).reply(false).build();
        when(lookups.findAllById(any())).thenReturn(List.of(l));
        when(comments.findRow(any(), any(), any())).thenReturn(Optional.of(CommentByPostEntity.builder().textContent(SECRET).build()));
        doThrow(new SecurityException(SECRET)).when(commentService).deleteComment(any(), any());
        bulk.deleteComments(me, List.of(a.toString()));
        when(reactions.restorePostReaction(any(), any(), any())).thenThrow(new IllegalStateException(SECRET));
        try { bulk.removeLikes(me, List.of(new ManageDtos.LikeRef(a.toString(), "post", null))); } catch (RuntimeException ignored) { }

        String out = everythingLogged();
        assertTrue(out.contains("posts.delete done=1 skipped=2"), out);
        for (UUID id : List.of(a, b, c, post, me)) assertFalse(out.contains(id.toString()), "an id was logged: " + id);
        assertFalse(out.contains(SECRET), out);
        assertFalse(out.matches("(?s).*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}.*"), "no uuid at all: " + out);
    }
}
