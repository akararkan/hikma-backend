package ak.dev.nibras.app.admin.content;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Mockito.*;

/** An admin restore changes what guests may see: the projection is told right after the status write. */
class GuestPurgeOnRestoreTest {

    @Test
    void restoringARemovedPostTellsTheGuestProjection() {
        UUID id = UUID.randomUUID();
        AdminContentService svc = mock(AdminContentService.class, CALLS_REAL_METHODS);
        PostByIdRepository repo = mock(PostByIdRepository.class);
        GuestVisibilityChangedPublisher purge = mock(GuestVisibilityChangedPublisher.class);
        ReflectionTestUtils.setField(svc, "postByIdRepo", repo);
        ReflectionTestUtils.setField(svc, "guestPurge", purge);
        when(repo.findById(id)).thenReturn(Optional.of(PostByIdEntity.builder().id(id).authorId(UUID.randomUUID())
                .status("REMOVED").createdAt(Instant.now()).build()));
        try { svc.restorePost(id); } catch (RuntimeException afterTheWrite) { /* later steps need collaborators this test does not wire */ }
        verify(purge).postVisibilityChanged(id);
    }
}
