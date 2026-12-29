package ak.dev.nibras.app.moderation.workflow;

import ak.dev.nibras.app.common.controller.MediaController;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.entity.MediaRendition;
import ak.dev.nibras.app.media.enums.MediaAssetType;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.media.service.MediaSignedUrlService;
import ak.dev.nibras.app.media.service.MediaVariantHydrator;
import ak.dev.nibras.app.media.video.VideoExposureGate;
import ak.dev.nibras.app.moderation.safety.MediaHoldService;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore;
import ak.dev.nibras.app.moderation.safety.MediaModerationStore.BlockInfo;
import ak.dev.nibras.app.moderation.safety.ShieldGemmaProperties;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * "No public URL before approval", at every place a URL can leave the system: the media proxy (GET and HEAD), list
 * hydration (feed / profile / stories), the CDN rewriter, the 'is this asset public' bulk lookup. Stores are mocks that
 * say what the row says; the unit under test is the decision each exposure point makes from it.
 */
class WorkflowExposureTest {

    WorkflowProperties props;
    MediaModerationStore mm;
    WorkflowStore wf;
    MediaHoldService holds;
    final UUID pending = UUID.randomUUID(), approved = UUID.randomUUID(), review = UUID.randomUUID();

    @BeforeEach
    void wire() {
        props = new WorkflowProperties();
        props.setMode(WorkflowMode.ENFORCE);
        props.setGrandfatherBefore(Instant.parse("2020-01-01T00:00:00Z"));
        mm = mock(MediaModerationStore.class);
        wf = mock(WorkflowStore.class);
        holds = new MediaHoldService(new ShieldGemmaProperties(), mm, 0);
        holds.attachWorkflow(props, wf);
        when(mm.blockInfo(pending)).thenReturn(Optional.of(new BlockInfo("PENDING", true, true)));
        when(mm.blockInfo(review)).thenReturn(Optional.of(new BlockInfo("HELD", true, false)));
        when(mm.blockInfo(approved)).thenReturn(Optional.of(new BlockInfo("APPROVED", true, false)));
    }

    // ── the proxy ────────────────────────────────────────────────────────

    private MediaController proxyWithGate(S3StorageService storage, VideoExposureGate gate) {
        return new MediaController(storage, mock(MediaSignedUrlService.class), mock(MediaRenditionRepository.class), holds, gate);
    }

    @Test
    void theProxyAnswers404ForEveryNonApprovedAssetAndNeverReadsStorage() {
        S3StorageService storage = mock(S3StorageService.class);
        VideoExposureGate gate = mock(VideoExposureGate.class);
        when(gate.isPublic(any())).thenReturn(true);
        MediaController c = proxyWithGate(storage, gate);
        for (UUID id : List.of(pending, review)) {
            for (String key : List.of("media/" + id + "/jpeg_1080.jpg", "media/" + id + "/original.mp4", "images/" + id + "/v1/medium.avif", "media/" + id + "/poster.jpg")) {
                var get = new MockHttpServletRequest("GET", "/api/v1/media/" + key);
                get.setRequestURI("/api/v1/media/" + key);
                assertEquals(HttpStatus.NOT_FOUND, c.serveMedia(get).getStatusCode(), "GET " + key);
                var head = new MockHttpServletRequest("HEAD", "/api/v1/media/" + key);
                head.setRequestURI("/api/v1/media/" + key);
                assertEquals(HttpStatus.NOT_FOUND, c.headMedia(head).getStatusCode(), "HEAD " + key);
            }
        }
        verifyNoInteractions(storage);
    }

    @Test
    void anApprovedAssetIsServedAsBefore() {
        S3StorageService storage = mock(S3StorageService.class);
        VideoExposureGate gate = mock(VideoExposureGate.class);
        when(storage.getObject(anyString(), any(), any())).thenReturn(new S3StorageService.S3ObjectStream(new ByteArrayInputStream(new byte[3]), "image/jpeg", 3));
        MediaController c = proxyWithGate(storage, gate);
        var req = new MockHttpServletRequest("GET", "/api/v1/media/media/" + approved + "/jpeg_1080.jpg");
        req.setRequestURI("/api/v1/media/media/" + approved + "/jpeg_1080.jpg");
        assertEquals(HttpStatus.OK, c.serveMedia(req).getStatusCode());
        verify(storage).getObject(anyString(), any(), any());
    }

    @Test
    void anAssetTheWorkflowNeverSawIsPrivateIfNewAndPublicIfLegacyAndOffReleasesEverything() {
        UUID fresh = UUID.randomUUID(), legacy = UUID.randomUUID();
        when(mm.blockInfo(fresh)).thenReturn(Optional.empty());
        when(mm.blockInfo(legacy)).thenReturn(Optional.empty());
        when(wf.isNewUnenrolled(org.mockito.ArgumentMatchers.eq(fresh), any())).thenReturn(true);
        when(wf.isNewUnenrolled(org.mockito.ArgumentMatchers.eq(legacy), any())).thenReturn(false);
        assertTrue(holds.isBlocked("media/" + fresh + "/x.jpg"), "new + unenrolled ⇒ private");
        assertFalse(holds.isBlocked("media/" + legacy + "/x.jpg"), "legacy ⇒ public as always");
        props.setMode(WorkflowMode.OFF);
        assertFalse(holds.isBlocked("media/" + pending + "/x.jpg"), "OFF: the flag is the rollback");
        verify(mm, never()).blockInfo(approved);
    }

    // ── list hydration ───────────────────────────────────────────────────

    @Test
    void hydrationHandsOutNoUrlsForNonApprovedAssets() {
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        MediaCdnRewriter cdn = new MediaCdnRewriter(new MediaProperties());
        MediaVariantHydrator h = new MediaVariantHydrator(assets, renditions, cdn);
        var hold = holds;
        injectHolds(h, hold);

        MediaAsset a1 = asset(pending), a2 = asset(approved);
        when(assets.findAllById(Set.of(pending, approved))).thenReturn(List.of(a1, a2));
        when(renditions.findByIdMediaIdIn(Set.of(pending, approved))).thenReturn(List.of(rendition(pending, "jpeg_1080"), rendition(approved, "jpeg_1080")));
        when(mm.blockInfos(any())).thenAnswer(inv -> Map.of(pending, new BlockInfo("PENDING", true, true), approved, new BlockInfo("APPROVED", true, false)));

        Map<UUID, MediaVariantHydrator.VariantSet> out = h.load(Set.of(pending, approved));
        var hidden = out.get(pending);
        assertTrue(hidden.hidden());
        assertTrue(hidden.variants().isEmpty(), "no URLs");
        assertNull(hidden.blurhash(), "not even a blurred hint");
        assertEquals(640, hidden.width(), "the frame size is kept so the layout does not jump");
        var visible = out.get(approved);
        assertFalse(visible.hidden());
        assertFalse(visible.variants().isEmpty());
    }

    @Test
    void whenNothingIsEnforcingHydrationIsUnchanged() {
        props.setMode(WorkflowMode.OFF);
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        MediaVariantHydrator h = new MediaVariantHydrator(assets, renditions, new MediaCdnRewriter(new MediaProperties()));
        injectHolds(h, holds);
        when(assets.findAllById(Set.of(pending))).thenReturn(List.of(asset(pending)));
        when(renditions.findByIdMediaIdIn(Set.of(pending))).thenReturn(List.of(rendition(pending, "jpeg_1080")));
        var set = h.load(Set.of(pending)).get(pending);
        assertFalse(set.hidden());
        verify(mm, never()).blockInfos(any());
    }

    // ── CDN ──────────────────────────────────────────────────────────────

    @Test
    void aQuarantinedAssetIsNeverHandedOutAsACdnUrl() {
        MediaProperties mp = new MediaProperties();
        mp.getServing().setCdnBase("https://cdn.example.com");
        mp.getServing().setCdnMode("BUCKET");
        MediaCdnRewriter cdn = new MediaCdnRewriter(mp);
        var f = fieldHolds(cdn);
        f.accept(holds);
        String blocked = "/api/v1/media/media/" + pending + "/feed.jpg";
        String ok = "/api/v1/media/media/" + approved + "/feed.jpg";
        assertEquals(blocked, cdn.rewrite(blocked), "stays proxy-relative (404 until approved)");
        assertEquals("https://cdn.example.com/media/" + approved + "/feed.jpg", cdn.rewrite(ok));
    }

    // ── bulk lookup + declared-upload validation ─────────────────────────

    @Test
    void theBulkLookupUsesOneQueryForAPage() {
        UUID fresh = UUID.randomUUID();
        when(mm.blockInfos(any())).thenReturn(Map.of(pending, new BlockInfo("PENDING", true, true), approved, new BlockInfo("APPROVED", true, false)));
        Map<UUID, LocalDateTime> created = Map.of(pending, LocalDateTime.now(), approved, LocalDateTime.now(), fresh, LocalDateTime.now());
        Set<UUID> blocked = holds.blockedAmong(created);
        assertEquals(Set.of(pending, fresh), blocked, "the unenrolled new asset is private; the approved one is not");
        verify(mm, times(1)).blockInfos(any());
    }

    @Test
    void declaredUploadsAreValidatedBeforeAnyByteMoves() {
        var ctl = new MediaModerationStatusController(null, null, new MediaProperties(), null, null, null);
        assertDoesNotThrow(() -> ctl.validateDeclared(new MediaModerationStatusController.UploadRequest("image/jpeg", 1000, null, "IMAGE", "a.jpg")));
        assertThrows(BadRequestException.class, () -> ctl.validateDeclared(new MediaModerationStatusController.UploadRequest("image/jpeg", 1000, null, "IMAGE", "run.exe")), "blocked extension");
        assertThrows(BadRequestException.class, () -> ctl.validateDeclared(new MediaModerationStatusController.UploadRequest("image/jpeg", 1000, null, "IMAGE", "clip.mp4")), "extension contradicts the mime");
        assertThrows(BadRequestException.class, () -> ctl.validateDeclared(new MediaModerationStatusController.UploadRequest("video/mp4", 1000, null, "IMAGE", "a.mp4")), "type contradicts the mime");
        assertDoesNotThrow(() -> ctl.validateDeclared(new MediaModerationStatusController.UploadRequest("video/mp4", 1000, null, "VIDEO", null)));
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private static MediaAsset asset(UUID id) {
        return MediaAsset.builder().id(id).ownerId(UUID.randomUUID()).type(MediaAssetType.IMAGE).width(640).height(480).blurhash("LKO2?U%2Tw=w]~RBVZRi};RPxuwH").build();
    }

    private static MediaRendition rendition(UUID id, String label) {
        return MediaRendition.builder().id(new MediaRendition.MediaRenditionId(id, label)).objectKey("media/" + id + "/" + label + ".jpg")
                .url("/api/v1/media/media/" + id + "/" + label + ".jpg").bytes(1000L).width(640).height(480).mime("image/jpeg").build();
    }

    private static void injectHolds(Object target, MediaHoldService h) { fieldHolds(target).accept(h); }

    private static java.util.function.Consumer<MediaHoldService> fieldHolds(Object target) {
        return h -> {
            try {
                var f = target.getClass().getDeclaredField("holds");
                f.setAccessible(true);
                f.set(target, h);
            } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        };
    }
}
