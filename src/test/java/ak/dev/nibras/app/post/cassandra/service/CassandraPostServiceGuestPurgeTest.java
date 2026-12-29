package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Every owner edit that can take a post away from guests (audience, held text, media hold, no-op) must tell the guest projection. */
class CassandraPostServiceGuestPurgeTest {

    final UUID postId = UUID.randomUUID(), author = UUID.randomUUID();
    CassandraPostService service;
    PostByIdRepository byId;
    ContentModerationService moderation;
    GuestVisibilityChangedPublisher purge;
    PostByIdEntity post;

    @BeforeEach
    void wire() {
        service = mock(CassandraPostService.class, CALLS_REAL_METHODS);
        byId = mock(PostByIdRepository.class);
        moderation = mock(ContentModerationService.class);
        purge = mock(GuestVisibilityChangedPublisher.class);
        ReflectionTestUtils.setField(service, "postByIdRepo", byId);
        ReflectionTestUtils.setField(service, "postByAuthorRepo", mock(PostByAuthorRepository.class));
        ReflectionTestUtils.setField(service, "contentModeration", moderation);
        ReflectionTestUtils.setField(service, "postSearchService", mock(PostSearchService.class));
        ReflectionTestUtils.setField(service, "hashtagService", mock(CassandraHashtagService.class));
        ReflectionTestUtils.setField(service, "guestPurge", purge);
        post = PostByIdEntity.builder().id(postId).authorId(author).status("PUBLISHED").visibility("PUBLIC")
                .textContent("hello").createdAt(Instant.now()).mediaUrls(List.of()).build();
        when(byId.findById(postId)).thenReturn(Optional.of(post));
    }

    private static CassandraPostService.EditPostCommand cmd(String text, String visibility) {
        return new CassandraPostService.EditPostCommand(text, visibility, null, null, null, null, null, null, null, null, null);
    }

    @Test
    void publicToOnlyMePurgesTheGuestProjection() {
        service.editPost(postId, author, cmd(null, "ONLY_ME"));
        verify(purge).postVisibilityChanged(postId);
    }

    @Test
    void publicToFollowersPurgesTheGuestProjection() {
        service.editPost(postId, author, cmd(null, "FOLLOWERS_ONLY"));
        verify(purge).postVisibilityChanged(postId);
    }

    @Test
    void aTextEditThatReentersModerationPurges() {
        when(moderation.submitOrThrow(any())).thenReturn(new ModerationOutcome(ModerationStatus.IN_REVIEW, null, null, 0, null, "MODEL", null));
        PostByIdEntity out = service.editPost(postId, author, cmd("borderline words", null));
        assertEquals("PENDING_REVIEW", out.getStatus());
        verify(purge).postVisibilityChanged(postId);
    }

    @Test
    void aCleanTextEditPurgesSoTheGuestCaptionIsNotStale() {
        when(moderation.submitOrThrow(any())).thenReturn(ModerationOutcome.passthrough("DISABLED"));
        service.editPost(postId, author, cmd("new caption", null));
        verify(purge).postVisibilityChanged(postId);
    }

    @Test
    void aNoOpEditDoesNotPurge() {
        service.editPost(postId, author, cmd("hello", null));
        verify(purge, never()).postVisibilityChanged(any());
    }

    @Test
    void aFailingPublisherNeverBlocksTheEdit() {
        doThrow(new RuntimeException("broker down")).when(purge).postVisibilityChanged(postId);
        assertEquals("ONLY_ME", service.editPost(postId, author, cmd(null, "ONLY_ME")).getVisibility());
    }
}
