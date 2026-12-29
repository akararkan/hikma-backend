package ak.dev.nibras.app.post.actions;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.post.cassandra.controller.CassandraFeedController;
import ak.dev.nibras.app.post.cassandra.controller.CassandraMediaController;
import ak.dev.nibras.app.post.cassandra.service.CassandraMediaService;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService.DeleteOutcome;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.entity.User;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** The routes: a guest gets 401 and nothing runs; the session user is the only identity; ETag and 204; the media door stays shut. */
class PostActionsControllersTest {

    final UUID userId = UUID.randomUUID(), postId = UUID.randomUUID();
    final User user = User.builder().id(userId).username("me").build();
    PostActionsService actions = mock(PostActionsService.class);
    PostTrashController trash = new PostTrashController(actions);
    CassandraFeedController feed = mock(CassandraFeedController.class, CALLS_REAL_METHODS);

    @BeforeEach
    void wire() {
        ReflectionTestUtils.setField(feed, "postActions", actions);
    }

    private JsonNode body() throws Exception { return new ObjectMapper().readTree("{\"caption\":\"x\"}"); }

    // ── PATCH / DELETE /posts/{id} ────────────────────────────────────────

    @Test
    void aGuestGets401OnEveryAction() throws Exception {
        assertThatThrownBy(() -> feed.editPost(postId, body(), null, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> feed.deletePost(postId, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> trash.restore(postId, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> trash.list(null, 20, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> trash.deleteForever(postId, null)).isInstanceOf(UnauthorizedException.class);
        verifyNoInteractions(actions);
    }

    @Test
    void thePatchUsesTheSessionUserAndSetsTheEtag() throws Exception {
        PostResponse out = PostResponse.unavailable(postId, "TEXT", null).withActions(null, 4L, true);
        when(actions.edit(eq(userId), eq(postId), any(), eq("\"3\""))).thenReturn(out);
        ResponseEntity<PostResponse> r = feed.editPost(postId, body(), "\"3\"", user);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().version()).isEqualTo(4L);
        assertThat(r.getHeaders().getETag()).isEqualTo("\"4\"");
    }

    @Test
    void theDeleteIs204EvenOnARepeat() {
        when(actions.delete(userId, postId)).thenReturn(DeleteOutcome.DELETED).thenReturn(DeleteOutcome.ALREADY_DELETED);
        assertThat(feed.deletePost(postId, user).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(feed.deletePost(postId, user).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(actions, times(2)).delete(userId, postId);
    }

    // ── restore / list / forever ──────────────────────────────────────────

    @Test
    void restoreListAndForeverTakeTheOwnerFromTheSession() {
        when(actions.restore(userId, postId)).thenReturn(PostResponse.unavailable(postId, "TEXT", null).withActions(null, 2L, true));
        assertThat(trash.restore(postId, user).getHeaders().getETag()).isEqualTo("\"2\"");
        var page = new PostActionsService.DeletedPage(List.of(), null);
        when(actions.recentlyDeleted(userId, "c", 5)).thenReturn(page);
        assertThat(trash.list("c", 5, user)).isSameAs(page);
        assertThat(trash.deleteForever(postId, user).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(actions).deleteForever(userId, postId);
    }

    @Test
    void thereIsNoWayToNameAnotherOwner() throws Exception {
        for (var m : PostTrashController.class.getDeclaredMethods()) {
            for (var p : m.getParameters()) assertThat(p.getName() + p.getType().getSimpleName()).doesNotContain("userId").doesNotContain("authorId");
        }
        // every route is guarded at the framework level too
        for (var m : PostTrashController.class.getDeclaredMethods()) {
            if (m.getDeclaringClass() == PostTrashController.class && (m.isAnnotationPresent(org.springframework.web.bind.annotation.GetMapping.class)
                    || m.isAnnotationPresent(org.springframework.web.bind.annotation.PostMapping.class)
                    || m.isAnnotationPresent(org.springframework.web.bind.annotation.DeleteMapping.class))) {
                assertThat(m.isAnnotationPresent(org.springframework.security.access.prepost.PreAuthorize.class)).as(m.getName()).isTrue();
            }
        }
    }

    // ── the media door ────────────────────────────────────────────────────

    @Test
    void addingOrReplacingAPostsMediaIsRefusedForEveryone() {
        CassandraMediaService media = mock(CassandraMediaService.class);
        CassandraMediaController c = new CassandraMediaController(media);
        assertThatThrownBy(() -> c.addMedia(postId, new CassandraMediaController.AddMediaRequest(0, "IMAGE", "https://evil.example/x.jpg", null, null, null, null, null, null), user))
                .isInstanceOfSatisfying(BadRequestException.class, e -> assertThat(e.getErrorCode()).isEqualTo("FIELD_NOT_EDITABLE"));
        assertThatThrownBy(() -> c.replaceAll(postId, List.of(), user)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> c.addMedia(postId, new CassandraMediaController.AddMediaRequest(0, "IMAGE", "u", null, null, null, null, null, null), null))
                .isInstanceOf(UnauthorizedException.class);
        verify(media, never()).addMedia(any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(media, never()).replaceAll(any(), any());
    }

    @Test
    void removingAnAlbumItemNeedsAnEditablePostOfYours() {
        CassandraMediaService media = mock(CassandraMediaService.class);
        CassandraMediaController c = new CassandraMediaController(media);
        UUID mediaId = UUID.randomUUID();
        c.remove(postId, mediaId, 0, user);
        verify(media).requireAuthor(postId, userId);
        verify(media).requireEditable(postId, userId);
        verify(media).removeMedia(postId, 0, mediaId);
    }
}
