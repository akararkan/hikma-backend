package ak.dev.nibras.app.create.job;

import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.create.job.PublishJobModel.ItemRow;
import ak.dev.nibras.app.create.job.PublishJobModel.Observation;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.enums.MediaStatus;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.media.video.VideoService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.post.cassandra.service.PostMediaResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the job believes about an upload comes only from the real pipelines; this scripts each of them. */
class ItemObserverTest {

    MediaAssetRepository assets = mock(MediaAssetRepository.class);
    PostMediaResolver resolver = mock(PostMediaResolver.class);
    UploadSessionService sessions = mock(UploadSessionService.class);
    VideoService video = mock(VideoService.class);
    MediaModerationStore moderation = mock(MediaModerationStore.class);
    ItemObserver observer;

    final UUID owner = UUID.randomUUID(), assetId = UUID.randomUUID(), jobId = UUID.randomUUID();

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    @BeforeEach
    void setUp() {
        observer = new ItemObserver(assets, resolver, provider(sessions), provider(video), provider(moderation));
    }

    private ItemRow image() { return item("IMAGE", assetId, null, 1000L, 0); }
    private ItemRow videoItem() { return item("VIDEO", assetId, null, 20_000_000L, 0); }

    private ItemRow item(String kind, UUID asset, UUID session, Long total, long confirmed) {
        return new ItemRow(UUID.randomUUID(), jobId, 0, kind, total, confirmed, PublishJobModel.I_PENDING, null, asset, null, session, null, null, null,
                null, "FIT", 0.5, 0.5, null, 0, null);
    }

    private MediaAsset asset(MediaStatus status, UUID ownerId, String error) {
        return MediaAsset.builder().id(assetId).ownerId(ownerId).type(MediaAssetType.IMAGE).status(status).originalBytes(1000L)
                .width(1000).height(1250).errorMessage(error).build();
    }

    private void has(MediaStatus status, String error) { when(assets.findById(assetId)).thenReturn(Optional.of(asset(status, owner, error))); }

    // ── the asset row ────────────────────────────────────────────────────────

    @Test
    void anAssetThatDoesNotExistYetIsStillUploading() {
        when(assets.findById(assetId)).thenReturn(Optional.empty());
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_UPLOADING);
    }

    @Test
    void someoneElsesAssetIsNeverBelievedOrUsed() {
        when(assets.findById(assetId)).thenReturn(Optional.of(asset(MediaStatus.READY, UUID.randomUUID(), null)));
        Observation o = observer.observe(owner, image());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_FAILED);
        assertThat(o.failCode()).isEqualTo("MEDIA_NOT_FOUND");
    }

    @Test
    void anUploadStillInFlightIsUploadingAndNothingIsConfirmed() {
        has(MediaStatus.PENDING, null);
        Observation o = observer.observe(owner, image());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_UPLOADING);
        assertThat(o.bytesConfirmed()).isNull();
        has(MediaStatus.UPLOADING, null);
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_UPLOADING);
    }

    @Test
    void failedModerationIsARejectionWithTheNeutralCode() {
        has(MediaStatus.FAILED_MODERATION, "nsfw 0.97");
        Observation o = observer.observe(owner, image());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_REJECTED);
        assertThat(o.failCode()).isEqualTo("MODERATION_NOT_APPROVED");
        assertThat(o.toString()).doesNotContain("0.97");          // the model's score never travels
    }

    @Test
    void failedValidationBecomesAFileProblemTheUserCanAct() {
        has(MediaStatus.FAILED_VALIDATION, "This format is not supported.");
        assertThat(observer.observe(owner, image()).failCode()).isEqualTo("UNSUPPORTED_FORMAT");
        has(MediaStatus.FAILED_VALIDATION, "file too large");
        assertThat(observer.observe(owner, videoItem()).failCode()).isEqualTo("VIDEO_TOO_LARGE");
        has(MediaStatus.FAILED_VALIDATION, "could not decode");
        assertThat(observer.observe(owner, image()).failCode()).isEqualTo("CORRUPT_FILE");
    }

    @Test
    void aProcessingFailureIsRetryable() {
        has(MediaStatus.FAILED_PROCESSING, "worker crashed");
        assertThat(observer.observe(owner, image()).failCode()).isEqualTo("PROCESSING_FAILED");
    }

    // ── readiness is decided by the same resolver the post uses ──────────────

    @Test
    void anItemIsReadyOnlyWhenTheResolverCanHandOutItsUrl() {
        has(MediaStatus.READY, null);
        Observation o = observer.observe(owner, image());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_READY);
        assertThat(o.width()).isEqualTo(1000);
        assertThat(o.height()).isEqualTo(1250);
        assertThat(o.bytesConfirmed()).isEqualTo(1000L);          // the upload is acknowledged: the server has the file
    }

    @Test
    void aPhotoStillBeingOptimizedIsProcessingNotReady() {
        has(MediaStatus.READY, null);
        when(resolver.resolve(any(), anyList())).thenThrow(new BadRequestException("still optimizing", "MEDIA_NOT_READY"));
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_PROCESSING);
    }

    @Test
    void anOptimizedPipelineThatIsNotServingYetIsACleanFailureNotAHang() {
        has(MediaStatus.READY, null);
        when(resolver.resolve(any(), anyList())).thenThrow(new BadRequestException("not active", "IMAGE_PIPELINE_NOT_ACTIVE"));
        Observation o = observer.observe(owner, image());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_FAILED);
        assertThat(o.failCode()).isEqualTo("UPLOAD_FAILED");
    }

    @Test
    void aUnexpectedResolverErrorKeepsTheItemProcessingInsteadOfFailingIt() {
        has(MediaStatus.READY, null);
        when(resolver.resolve(any(), anyList())).thenThrow(new IllegalStateException("db blip"));
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_PROCESSING);
    }

    @Test
    void aModerationRejectionOfAnAlreadyReadyAssetWins() {
        has(MediaStatus.READY, null);
        when(moderation.blockInfo(assetId)).thenReturn(Optional.of(new MediaModerationStore.BlockInfo("REJECTED", true, true)));
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_REJECTED);
    }

    @Test
    void aHeldAssetIsNotRejectedItIsSimplyReadyAndThePostWillWait() {
        has(MediaStatus.READY, null);
        when(moderation.blockInfo(assetId)).thenReturn(Optional.of(new MediaModerationStore.BlockInfo("REVIEW", true, true)));
        assertThat(observer.observe(owner, image()).state()).isEqualTo(PublishJobModel.I_READY);
    }

    // ── video pipeline ───────────────────────────────────────────────────────

    private VideoService.StatusView status(String status, boolean playable, String errorCode) {
        return new VideoService.StatusView(assetId, status, playable, 0, null, errorCode, null, 1080, 1920, 14_000L, null, null, null, null, List.of());
    }

    @Test
    void aPlayableVideoIsReadyEvenWhileTheRestOfTheLadderIsStillEncoding() {
        MediaAsset a = asset(MediaStatus.PROCESSING, owner, null);
        when(assets.findById(assetId)).thenReturn(Optional.of(a));
        when(video.owns(assetId)).thenReturn(true);
        when(video.status(owner, assetId)).thenReturn(status("PARTIAL", true, null));
        Observation o = observer.observe(owner, videoItem());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_READY);
    }

    @Test
    void aVideoThatIsStillBeingEncodedIsProcessing() {
        when(assets.findById(assetId)).thenReturn(Optional.of(asset(MediaStatus.PROCESSING, owner, null)));
        when(video.owns(assetId)).thenReturn(true);
        when(video.status(owner, assetId)).thenReturn(status("PROCESSING", false, null));
        Observation o = observer.observe(owner, videoItem());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_PROCESSING);
        assertThat(o.durationMs()).isEqualTo(14_000);
    }

    @Test
    void aVideoTheSizeRuleRefusedIsTooLargeWithATrimPath() {
        when(assets.findById(assetId)).thenReturn(Optional.of(asset(MediaStatus.PROCESSING, owner, null)));
        when(video.owns(assetId)).thenReturn(true);
        when(video.status(owner, assetId)).thenReturn(status("REJECTED", false, "VIDEO_TOO_LARGE"));
        Observation o = observer.observe(owner, videoItem());
        assertThat(o.state()).isEqualTo(PublishJobModel.I_FAILED);
        assertThat(o.failCode()).isEqualTo("VIDEO_TOO_LARGE");
    }

    @Test
    void aVideoThePipelineDoesNotOwnFallsBackToTheAssetRow() {
        has(MediaStatus.READY, null);
        when(video.owns(assetId)).thenReturn(false);
        assertThat(observer.observe(owner, videoItem()).state()).isEqualTo(PublishJobModel.I_READY);
    }

    // ── resumable chunk sessions ─────────────────────────────────────────────

    @Test
    void anItemWithNoUploadYetIsPending() {
        assertThat(observer.observe(owner, item("IMAGE", null, null, 1000L, 0)).state()).isEqualTo(PublishJobModel.I_PENDING);
    }

    @Test
    void confirmedBytesAreTheChunksTheServerReallyHas() {
        UUID session = UUID.randomUUID();
        when(sessions.status(owner, session)).thenReturn(new UploadSessionService.SessionStatus(session, 1_000_000L, 10, List.of(0, 1, 2), Instant.now().plusSeconds(60)));
        Observation o = observer.observe(owner, item("VIDEO", null, session, 8_000_000L, 0));
        assertThat(o.state()).isEqualTo(PublishJobModel.I_UPLOADING);
        assertThat(o.bytesConfirmed()).isEqualTo(3_000_000L);
    }

    @Test
    void confirmedBytesNeverExceedTheDeclaredTotal() {
        UUID session = UUID.randomUUID();
        when(sessions.status(owner, session)).thenReturn(new UploadSessionService.SessionStatus(session, 1_000_000L, 10, List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), Instant.now().plusSeconds(60)));
        assertThat(observer.observe(owner, item("VIDEO", null, session, 8_500_000L, 0)).bytesConfirmed()).isEqualTo(8_500_000L);
    }

    @Test
    void aClosedSessionJustMeansTheClientWillAttachTheFinishedAsset() {
        UUID session = UUID.randomUUID();
        when(sessions.status(owner, session)).thenThrow(new ResourceNotFoundException("Upload session", "id", session));
        Observation o = observer.observe(owner, item("VIDEO", null, session, 8_000_000L, 0));
        assertThat(o.state()).isEqualTo(PublishJobModel.I_UPLOADING);
        assertThat(o.bytesConfirmed()).isNull();          // no new claim; the previous confirmed value stands
    }

    // ── pure classification and item bookkeeping ─────────────────────────────

    @Test
    void videoFailureCodesMapToWhatTheUserCanDo() {
        assertThat(ItemObserver.videoFailCode("VIDEO_TOO_LARGE")).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(ItemObserver.videoFailCode("SIZE_MISMATCH")).isEqualTo("VIDEO_TOO_LARGE");
        assertThat(ItemObserver.videoFailCode("UNSUPPORTED_FORMAT")).isEqualTo("UNSUPPORTED_FORMAT");
        assertThat(ItemObserver.videoFailCode("INVALID_VIDEO")).isEqualTo("CORRUPT_FILE");
        assertThat(ItemObserver.videoFailCode("DURATION_TOO_LONG")).isEqualTo("CORRUPT_FILE");
        assertThat(ItemObserver.videoFailCode(null)).isEqualTo("PROCESSING_FAILED");
        assertThat(ItemObserver.videoFailCode("SOMETHING_NEW")).isEqualTo("PROCESSING_FAILED");
    }

    @Test
    void aLaterItemStateIsNeverFallenBackFrom() {
        ItemRow ready = new ItemRow(UUID.randomUUID(), jobId, 0, "IMAGE", 1000L, 1000, PublishJobModel.I_READY, null, assetId, null, null, null,
                1000, 1250, null, "FIT", 0.5, 0.5, null, 0, null);
        ItemRow after = PublishJobService.applyObservation(ready, Observation.of(PublishJobModel.I_UPLOADING));
        assertThat(after.state()).isEqualTo(PublishJobModel.I_READY);          // the pipelines only move forward
    }

    @Test
    void confirmedBytesOnlyEverGrowAndAreCappedAtTheTotal() {
        ItemRow it = item("IMAGE", assetId, null, 1000L, 600);
        ItemRow a = PublishJobService.applyObservation(it, new Observation(PublishJobModel.I_UPLOADING, null, null, null, null, null, 300L));
        assertThat(a.bytesConfirmed()).isEqualTo(600);          // never backward
        ItemRow b = PublishJobService.applyObservation(it, new Observation(PublishJobModel.I_UPLOADING, null, null, null, null, null, 5000L));
        assertThat(b.bytesConfirmed()).isEqualTo(1000);          // never past the total
    }

    @Test
    void theRealSizeFromThePipelineReplacesTheClientsHint() {
        ItemRow it = new ItemRow(UUID.randomUUID(), jobId, 0, "IMAGE", 1000L, 0, PublishJobModel.I_UPLOADING, null, assetId, null, null, null, 10, 10,
                null, "FIT", 0.5, 0.5, null, 0, null);
        ItemRow n = PublishJobService.applyObservation(it, new Observation(PublishJobModel.I_READY, null, 3000, 4000, null, 1000L, 1000L));
        assertThat(n.width()).isEqualTo(3000);
        assertThat(n.height()).isEqualTo(4000);
    }

    @Test
    void failureHintsPointToTheNextAction() {
        assertThat(PublishJobService.hintFor("VIDEO_TOO_LARGE")).isEqualTo("TRIM");
        assertThat(PublishJobService.hintFor("UNSUPPORTED_FORMAT")).isEqualTo("CHOOSE_ANOTHER");
        assertThat(PublishJobService.hintFor("CORRUPT_FILE")).isEqualTo("CHOOSE_ANOTHER");
        assertThat(PublishJobService.hintFor("NETWORK_LOST")).isEqualTo("RETRY_NOW");
        assertThat(PublishJobService.hintFor("SERVER_BUSY")).isEqualTo("RETRY_LATER");
        assertThat(PublishJobService.hintFor("TARGET_CREATE_FAILED")).isEqualTo("RETRY_LATER");
        assertThat(PublishJobService.hintFor(null)).isNull();
    }

    @Test
    void everyFailureCodeIsExactlyOneOfFinalOrRetryable() {
        for (String c : PublishJobService.FINAL_CODES) assertThat(PublishJobService.RETRYABLE_CODES).doesNotContain(c);
        assertThat(PublishJobService.FINAL_CODES).contains("VIDEO_TOO_LARGE", "UNSUPPORTED_FORMAT", "CORRUPT_FILE");
        assertThat(PublishJobService.RETRYABLE_CODES).contains("NETWORK_LOST", "SERVER_BUSY", "UPLOAD_FAILED");
    }
}
