package ak.dev.nibras.app.moderation.applier;

import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * deletePost keeps the row with status DELETED (soft delete), so a verdict that lands after the author deleted a held
 * post finds a row, not null. Approval must only publish a post that is waiting on it — never a deleted or
 * admin-removed one (that would fan it out and notify followers) — and a rejection must not turn DELETED into REJECTED.
 */
class PostModerationApplierTest {

    private final PostByIdRepository posts = mock(PostByIdRepository.class);
    private final CassandraPostService postService = mock(CassandraPostService.class);
    private final PostSearchService search = mock(PostSearchService.class);
    private final PostModerationApplier applier =
            new PostModerationApplier(posts, postService, search, mock(ContentTagService.class));

    private PostByIdEntity post(String status) {
        PostByIdEntity p = PostByIdEntity.builder().id(UUID.randomUUID()).authorId(UUID.randomUUID())
                .status(status).textContent("hello").mediaUrls(List.of()).build();
        when(posts.findById(p.getId())).thenReturn(Optional.of(p));
        return p;
    }

    private static ModerationCase caseFor(PostByIdEntity p) {
        return ModerationCase.builder().entityRef(p.getId().toString()).build();
    }

    @Test
    void approvingAPostDeletedWhileHeldDoesNotPublishIt() {
        PostByIdEntity p = post("DELETED");
        applier.onApproved(caseFor(p));
        assertEquals("DELETED", p.getStatus());
        verify(posts, never()).save(any());
        verifyNoInteractions(postService);
    }

    @Test
    void approvingAnAdminRemovedPostDoesNotPublishIt() {
        PostByIdEntity p = post("REMOVED");
        applier.onApproved(caseFor(p));
        assertEquals("REMOVED", p.getStatus());
        verifyNoInteractions(postService);
    }

    @Test
    void approvingAHeldPostPublishesItOnce() {
        PostByIdEntity p = post("PENDING_REVIEW");
        applier.onApproved(caseFor(p));
        assertEquals("PUBLISHED", p.getStatus());
        verify(postService).publishSideEffects(eq(p), eq("hello"), isNull());
        // A re-drive of the same case finds it PUBLISHED and does nothing.
        applier.onApproved(caseFor(p));
        verify(postService, times(1)).publishSideEffects(any(), any(), any());
    }

    @Test
    void anAdminReversingARejectionStillPublishes() {
        PostByIdEntity p = post("REJECTED");
        applier.onApproved(caseFor(p));
        assertEquals("PUBLISHED", p.getStatus());
    }

    @Test
    void rejectingADeletedPostLeavesItDeleted() {
        PostByIdEntity p = post("DELETED");
        applier.onRejected(caseFor(p));
        assertEquals("DELETED", p.getStatus());
        verify(posts, never()).save(any());
    }
}
