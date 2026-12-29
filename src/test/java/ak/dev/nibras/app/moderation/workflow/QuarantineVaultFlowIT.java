package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.ShieldGemmaProperties;
import ak.dev.nibras.app.user.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * ENFORCE with a bucket-fronting CDN: the workflow seals on intake, releases on approval, keeps rejected files sealed,
 * and the app now STARTS in BUCKET mode when the storage can move objects (it used to refuse).
 */
class QuarantineVaultFlowIT extends WorkflowDbSupport {

    WorkflowProperties props;
    MediaProperties media;
    FakeBucketStorage bucket;
    QuarantineVault vault;
    MediaHoldService holds;
    ModerationWorkflowService workflow;
    WorkflowDownstream downstream;
    final UUID asset = UUID.randomUUID(), owner = UUID.randomUUID();

    @BeforeEach
    void wire() {
        props = enforcing();
        media = new MediaProperties();
        media.getServing().setCdnMode("BUCKET");
        media.getServing().setCdnBase("https://cdn.example.com");
        bucket = new FakeBucketStorage();
        vault = new QuarantineVault(bucket, props, media, jdbc, meters);
        holds = new MediaHoldService(new ShieldGemmaProperties(), new MediaModerationStore(jdbc, MAPPER), 0);
        holds.attachWorkflow(props, store);
        workflow = new ModerationWorkflowService(props, store, holds, mock(MediaAssetRepository.class), media, meters, passthroughTm);
        workflow.attachVault(vault);
        downstream = new WorkflowDownstream(props, holds, mock(PostPublicationGate.class), mock(NotificationService.class));
        downstream.attachVault(vault);
        bucket.put("media/" + asset + "/feed.webp", "pixels");
        bucket.put("images/" + asset + "/v1/medium.avif", "pixels2");
    }

    @Test
    void anUploadIsOutOfTheCdnsReachFromTheMomentItIsEnrolled() {
        assertTrue(workflow.intake(asset, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null));
        assertFalse(bucket.has("media/" + asset + "/feed.webp"), "the bucket CDN must not be able to serve it");
        assertTrue(bucket.has("quarantine/media/" + asset + "/feed.webp"));
        assertTrue(bucket.has("quarantine/images/" + asset + "/v1/medium.avif"));
        assertTrue(holds.isAssetBlocked(asset), "the proxy refuses it too");
    }

    @Test
    void approvalPutsTheObjectsBackBeforeItIsAnnounced() {
        workflow.intake(asset, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);
        store.cas(asset, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.APPROVED, null, "APPROVED", "t", "system", true, 30);
        downstream.approved(asset, owner, false);
        assertTrue(bucket.has("media/" + asset + "/feed.webp"));
        assertTrue(bucket.has("images/" + asset + "/v1/medium.avif"));
        assertTrue(bucket.objects.keySet().stream().noneMatch(k -> k.startsWith("quarantine/")));
        assertFalse(holds.isAssetBlocked(asset));
    }

    @Test
    void aRejectedFileStaysSealed() {
        workflow.intake(asset, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);
        store.cas(asset, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.REJECTED, null, "REJECTED", "t", "system", false, 30);
        downstream.rejected(asset, owner);
        assertFalse(bucket.has("media/" + asset + "/feed.webp"));
        assertTrue(bucket.has("quarantine/media/" + asset + "/feed.webp"));
        assertTrue(holds.isAssetBlocked(asset));
    }

    @Test
    void anOverturnedRejectionIsReleasedToo() {
        workflow.intake(asset, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);
        store.cas(asset, EnumSet.of(WorkflowStatus.PENDING_SCAN), WorkflowStatus.REJECTED, null, "REJECTED", "t", "system", false, 30);
        store.cas(asset, EnumSet.of(WorkflowStatus.REJECTED), WorkflowStatus.APPROVED, null, "APPROVED", "appeal", "moderator", true, 30);
        downstream.approved(asset, owner, true);
        assertTrue(bucket.has("media/" + asset + "/feed.webp"));
    }

    @Test
    void enforceNowStartsInBucketModeWhenTheStorageCanMoveObjects() {
        assertDoesNotThrow(workflow::validate);
    }

    @Test
    void enforceStillRefusesBucketModeOnAStorageThatCannotMoveObjects() {
        FakeBucketStorage dumb = new FakeBucketStorage() { @Override public boolean supportsObjectMove() { return false; } };
        workflow.attachVault(new QuarantineVault(dumb, props, media, jdbc, meters));
        IllegalStateException e = assertThrows(IllegalStateException.class, workflow::validate);
        assertTrue(e.getMessage().contains("cannot move objects"), e.getMessage());
        props.setAllowBucketCdn(true);                                   // the explicit, documented opt-out still works
        assertDoesNotThrow(workflow::validate);
    }

    @Test
    void proxyModeNeverSealsAnything() {
        media.getServing().setCdnMode("PROXY");
        workflow.intake(asset, owner, MediaSurface.POST_MEDIA, MediaKind.IMAGE, null);
        assertTrue(bucket.has("media/" + asset + "/feed.webp"));
    }
}
