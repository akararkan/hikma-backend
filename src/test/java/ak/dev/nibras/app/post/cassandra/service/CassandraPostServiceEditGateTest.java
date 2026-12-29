package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.workflow.PostPublicationGate;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * An EDIT that adds or swaps media must go through the same quarantine gate as a new post: while any current media is
 * unapproved the post is hidden again (status PENDING_REVIEW), withdrawn from search and the tag feeds, and its waits
 * are recorded as "edit" waits. The service is built without a constructor (only the collaborators editPost touches are
 * wired) — the gate's own state machine is covered by PostPublicationGateIT.
 */
class CassandraPostServiceEditGateTest {

    final UUID postId = UUID.randomUUID(), author = UUID.randomUUID(), pending = UUID.randomUUID();
    CassandraPostService service;
    PostByIdRepository byId;
    PostSearchService search;
    CassandraHashtagService hashtags;
    PostPublicationGate gate;
    PostByIdEntity post;

    @BeforeEach
    void wire() {
        service = mock(CassandraPostService.class, CALLS_REAL_METHODS);
        byId = mock(PostByIdRepository.class);
        search = mock(PostSearchService.class);
        hashtags = mock(CassandraHashtagService.class);
        gate = mock(PostPublicationGate.class);
        ReflectionTestUtils.setField(service, "postByIdRepo", byId);
        ReflectionTestUtils.setField(service, "postByAuthorRepo", mock(PostByAuthorRepository.class));
        ReflectionTestUtils.setField(service, "contentModeration", mock(ContentModerationService.class));
        ReflectionTestUtils.setField(service, "postSearchService", search);
        ReflectionTestUtils.setField(service, "hashtagService", hashtags);
        ReflectionTestUtils.setField(service, "mediaGate", gate);
        post = PostByIdEntity.builder().id(postId).authorId(author).status("PUBLISHED").visibility("PUBLIC")
                .textContent("hello #nibras").createdAt(Instant.now()).mediaUrls(List.of()).build();
        when(byId.findById(postId)).thenReturn(Optional.of(post));
    }

    private CassandraPostService.EditPostCommand mediaEdit(String... urls) {
        return new CassandraPostService.EditPostCommand(null, null, null, null, null, null, null, List.of(urls), List.of("IMAGE"), null, null);
    }

    @Test
    void anEditThatAddsUnapprovedMediaHidesThePostAndWithdrawsItFromSearchAndTags() {
        String url = "/api/v1/media/media/" + pending + "/feed.webp";
        when(gate.unapprovedUrls(List.of(url))).thenReturn(List.of(pending));
        PostByIdEntity out = service.editPost(postId, author, mediaEdit(url));

        assertEquals("PENDING_REVIEW", out.getStatus(), "not public until the new media is approved");
        verify(gate).replaceWaits(postId, List.of(pending), true);           // it WAS published: release is edit-side-effects only
        verify(search).deleteAsync(postId);
        verify(hashtags).clearEntitiesForPost(eq(postId), eq("hello #nibras"), any());
        verify(search, never()).indexAsync(any());                           // no re-index of a hidden post
    }

    @Test
    void anEditWithOnlyApprovedMediaIsAnOrdinaryEdit() {
        String url = "/api/v1/media/media/" + UUID.randomUUID() + "/feed.webp";
        when(gate.unapprovedUrls(any())).thenReturn(List.of());
        when(gate.hasWaits(postId)).thenReturn(false);
        PostByIdEntity out = service.editPost(postId, author, mediaEdit(url));

        assertEquals("PUBLISHED", out.getStatus());
        verify(gate, never()).replaceWaits(any(), any(), anyBoolean());
        verify(search).indexAsync(any());
        verify(search, never()).deleteAsync(any());
    }

    @Test
    void editingUnapprovedMediaOutOfAWaitingPostReleasesTheWait() {
        post.setStatus("PENDING_REVIEW");
        when(gate.hasWaits(postId)).thenReturn(true);
        when(gate.unapprovedUrls(any())).thenReturn(List.of());
        service.editPost(postId, author, mediaEdit("https://elsewhere.example/ok.jpg"));
        verify(gate).replaceWaits(postId, List.of(), false);                  // wasPublished=false: the post is hidden right now
    }

    @Test
    void aTextEditCannotReleaseAPostThatIsStillWaitingForMedia() {
        post.setStatus("PENDING_REVIEW");
        when(gate.hasWaits(postId)).thenReturn(true);
        var text = new CassandraPostService.EditPostCommand("new words", null, null, null, null, null, null, null, null, null, null);
        var cm = (ContentModerationService) ReflectionTestUtils.getField(service, "contentModeration");
        when(cm.submitOrThrow(any())).thenReturn(ak.dev.nibras.app.moderation.service.ModerationOutcome.passthrough("DISABLED"));
        PostByIdEntity out = service.editPost(postId, author, text);
        assertEquals("PENDING_REVIEW", out.getStatus(), "the clean text must not publish a post whose media is still private");
    }

    @Test
    void withTheWorkflowOffNothingChangesForEdits() {
        ReflectionTestUtils.setField(service, "mediaGate", null);
        PostByIdEntity out = service.editPost(postId, author, mediaEdit("/api/v1/media/media/" + pending + "/feed.webp"));
        assertEquals("PUBLISHED", out.getStatus());
        verify(search).indexAsync(any());
    }

    @Test
    void anAdminRemovedPostCannotBeEditedOrMovedOutOfRemoved() {
        post.setStatus("REMOVED");
        var text = new CassandraPostService.EditPostCommand("new words", null, null, null, null, null, null, null, null, null, null);
        assertNull(service.editPost(postId, author, text), "refused like a deleted post (404)");
        assertEquals("REMOVED", post.getStatus());
        verify(byId, never()).save(any());
    }

    @Test
    void visibilityIsCheckedAgainstPostVisibility() {
        var bogus = new CassandraPostService.EditPostCommand(null, "EVERYONE", null, null, null, null, null, null, null, null, null);
        assertThrows(ak.dev.nibras.app.common.exception.BadRequestException.class, () -> service.editPost(postId, author, bogus));
        verify(byId, never()).save(any());

        var lower = new CassandraPostService.EditPostCommand(null, "only_me", null, null, null, null, null, null, null, null, null);
        assertEquals("ONLY_ME", service.editPost(postId, author, lower).getVisibility());
    }

    private static boolean anyBoolean() { return Mockito.anyBoolean(); }
}
