package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.ShieldGemmaProperties;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraPostService;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * "A post with any non-approved media is not public, not indexed and not notified until all of its media is approved."
 * The waits table is real (local Postgres, rolled back); posts, search and fan-out are mocks that record what happens.
 */
class PostPublicationGateIT extends WorkflowDbSupport {

    WorkflowProperties props;
    MediaHoldService holds;
    PostPublicationGate gate;
    CassandraPostService postService;
    PostByIdRepository posts;
    ModerationCaseRepository cases;
    PostSearchService search;
    PostByIdEntity post;

    final UUID postId = UUID.randomUUID();
    final UUID a1 = UUID.randomUUID(), a2 = UUID.randomUUID();
    final UUID owner = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    @BeforeEach
    void wire() {
        props = enforcing();
        MediaModerationStore mm = new MediaModerationStore(jdbc, MAPPER);
        holds = new MediaHoldService(new ShieldGemmaProperties(), mm, 0);
        holds.attachWorkflow(props, store);
        postService = mock(CassandraPostService.class);
        ObjectProvider<CassandraPostService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(postService);
        posts = mock(PostByIdRepository.class);
        cases = mock(ModerationCaseRepository.class);
        search = mock(PostSearchService.class);
        gate = new PostPublicationGate(props, holds, jdbc, provider, posts, cases, search, mock(ContentTagService.class));
        post = PostByIdEntity.builder().id(postId).authorId(owner).status("PENDING_REVIEW").textContent("hello").mediaUrls(List.of("/api/v1/media/media/" + a1 + "/x.jpg")).build();
        when(posts.findById(postId)).thenReturn(Optional.of(post));
        when(cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(any(), any())).thenReturn(Optional.empty());
        store.enrol(a1, owner, "post-media", "IMAGE", true, null, "WF_TEST");
        store.enrol(a2, owner, "post-media", "IMAGE", true, null, "WF_TEST");
    }

    private void approve(UUID asset) {
        store.cas(asset, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.APPROVED, null, "APPROVED", "t", "system", true, 30);
    }

    @Test
    void onlyUnapprovedMediaHoldsAPostAndOnlyWhenEnforcing() {
        assertEquals(List.of(a1, a2), gate.unapproved(List.of(a1.toString(), a2.toString(), "", "not-a-uuid")));
        approve(a1);
        assertEquals(List.of(a2), gate.unapproved(List.of(a1.toString(), a2.toString())));
        assertTrue(gate.unapproved(null).isEmpty());
        props.setMode(WorkflowMode.SHADOW);
        assertTrue(gate.unapproved(List.of(a2.toString())).isEmpty(), "SHADOW never holds a post");
        props.setMode(WorkflowMode.OFF);
        assertTrue(gate.unapproved(List.of(a2.toString())).isEmpty(), "OFF leaves post creation untouched");
    }

    @Test
    void thePostPublishesOnceAfterItsLastAssetIsApproved() {
        gate.registerWaits(postId, List.of(a1, a2));
        assertTrue(gate.hasWaits(postId));
        verify(postService, never()).publishSideEffects(any(), any(), any());

        approve(a1);
        gate.onAssetApproved(a1);
        assertTrue(gate.hasWaits(postId), "one asset is still private");
        verify(postService, never()).publishSideEffects(any(), any(), any());
        assertEquals("PENDING_REVIEW", post.getStatus());

        approve(a2);
        gate.onAssetApproved(a2);
        assertFalse(gate.hasWaits(postId));
        assertEquals("PUBLISHED", post.getStatus());
        verify(postService, times(1)).publishSideEffects(any(), any(), any());        // fan-out, search index, tags — the one publication path

        gate.onAssetApproved(a2);                                                      // a duplicate event
        gate.reconcileAll(10);
        verify(postService, times(1)).publishSideEffects(any(), any(), any());
    }

    @Test
    void anAssetApprovedBeforeTheWaitIsRegisteredDoesNotStrandThePost() {
        approve(a1);
        gate.registerWaits(postId, List.of(a1));
        assertFalse(gate.hasWaits(postId));
        verify(postService, times(1)).publishSideEffects(any(), any(), any());
        assertEquals("PUBLISHED", post.getStatus());
    }

    @Test
    void aPostWhoseTextIsStillUnderReviewIsNotPublishedByTheMedia() {
        ModerationCase held = ModerationCase.builder().status(ModerationStatus.IN_REVIEW).build();
        when(cases.findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(any(), any())).thenReturn(Optional.of(held));
        gate.registerWaits(postId, List.of(a1));
        approve(a1);
        gate.onAssetApproved(a1);
        verify(postService, never()).publishSideEffects(any(), any(), any());
        assertEquals("PENDING_REVIEW", post.getStatus(), "the text decision publishes it later (PostModerationApplier)");
        assertFalse(gate.hasWaits(postId), "the media wait is cleared so the text applier can publish");
    }

    @Test
    void aRejectedAssetRejectsTheWaitingPostAndDeIndexesIt() {
        gate.registerWaits(postId, List.of(a1, a2));
        gate.onAssetRejected(a1);
        assertEquals("REJECTED", post.getStatus());
        verify(search).deleteAsync(postId);
        verify(postService, never()).publishSideEffects(any(), any(), any());
        assertFalse(gate.hasWaits(postId));
    }

    // ── EDITS: media added to an already-published post goes through the same gate ──────────────────────────────

    @Test
    void urlsOfUnapprovedAssetsAreFoundInStoredMediaUrls() {
        approve(a2);
        assertEquals(List.of(a1), gate.unapprovedUrls(java.util.Arrays.asList(
                "/api/v1/media/media/" + a1 + "/feed.webp", "https://cdn.example.com/media/" + a2 + "/feed.webp",
                "/api/v1/media/media/" + a1 + "/thumb.webp", "https://elsewhere.example/photo.jpg", null)));
        props.setMode(WorkflowMode.SHADOW);
        assertTrue(gate.unapprovedUrls(List.of("/api/v1/media/media/" + a1 + "/feed.webp")).isEmpty(), "SHADOW never holds an edit");
    }

    @Test
    void anEditHeldPostIsRepublishedWithEditSideEffectsOnlyNeverTheFullFanOut() {
        post.setStatus("PENDING_REVIEW");                                  // the edit already flipped it back to hidden
        gate.replaceWaits(postId, List.of(a1), true);                      // it WAS published before the edit
        assertTrue(gate.hasWaits(postId));
        verify(postService, never()).republishEditedText(any(), any());

        approve(a1);
        gate.onAssetApproved(a1);
        assertEquals("PUBLISHED", post.getStatus());
        verify(postService, times(1)).republishEditedText(any(), any());
        verify(postService, never()).publishSideEffects(any(), any(), any());   // would duplicate every follower's feed row + notification
    }

    @Test
    void theEditFlagSurvivesASecondEdit() {
        post.setStatus("PENDING_REVIEW");
        gate.replaceWaits(postId, List.of(a1), true);
        gate.replaceWaits(postId, List.of(a1, a2), false);                 // second edit: the post is hidden now, so wasPublished=false
        approve(a1); gate.onAssetApproved(a1);
        approve(a2); gate.onAssetApproved(a2);
        verify(postService, times(1)).republishEditedText(any(), any());
        verify(postService, never()).publishSideEffects(any(), any(), any());
    }

    @Test
    void aCreateHeldPostThatIsLaterEditedStillGetsTheFullPublication() {
        gate.registerWaits(postId, List.of(a1));                           // created hidden — never published
        gate.replaceWaits(postId, List.of(a1, a2), false);                 // an edit adds more media
        approve(a1); gate.onAssetApproved(a1);
        approve(a2); gate.onAssetApproved(a2);
        verify(postService, times(1)).publishSideEffects(any(), any(), any());
        verify(postService, never()).republishEditedText(any(), any());
    }

    @Test
    void editingTheUnapprovedMediaOutClearsTheWaitAndRepublishes() {
        post.setStatus("PENDING_REVIEW");
        gate.replaceWaits(postId, List.of(a1), true);
        assertTrue(gate.hasWaits(postId));
        gate.replaceWaits(postId, List.of(), false);                       // the author removed the photo
        assertFalse(gate.hasWaits(postId));
        assertEquals("PUBLISHED", post.getStatus());
        verify(postService, times(1)).republishEditedText(any(), any());
        // …and the removed asset being rejected later no longer touches the post
        gate.onAssetRejected(a1);
        assertEquals("PUBLISHED", post.getStatus());
    }

    @Test
    void swappingToAnApprovedAssetWhileWaitingOnAnotherReleasesThePost() {
        post.setStatus("PENDING_REVIEW");
        gate.replaceWaits(postId, List.of(a1), true);
        approve(a2);
        gate.replaceWaits(postId, List.of(), true);                        // now shows only the approved a2
        assertEquals("PUBLISHED", post.getStatus());
    }
}
