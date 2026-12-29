package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.attachments.ChatAttachmentDtos.DeclareRequest;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.media.config.MediaProperties;
import ak.dev.nibras.app.media.dto.IngestResult;
import ak.dev.nibras.app.media.enums.MediaKind;
import ak.dev.nibras.app.media.enums.MediaSurface;
import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.media.service.MediaSignedUrlService;
import ak.dev.nibras.app.media.service.UploadSessionService;
import ak.dev.nibras.app.research.service.S3StorageService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatAttachmentServiceTest {

    ChatMediaProperties props = new ChatMediaProperties();
    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ChatMembershipGuard guard = mock(ChatMembershipGuard.class);
    UploadSessionService uploads = mock(UploadSessionService.class);
    MediaIngestService ingest = mock(MediaIngestService.class);
    ChatAttachmentProcessor processor = mock(ChatAttachmentProcessor.class);
    ChatAttachmentEvents events = mock(ChatAttachmentEvents.class);
    S3StorageService storage = mock(S3StorageService.class);
    MediaProperties mediaProps = new MediaProperties();
    MediaSignedUrlService signer;
    RateLimiter rateLimiter = mock(RateLimiter.class);
    ChatAttachmentService service;

    final UUID user = UUID.randomUUID();
    final UUID other = UUID.randomUUID();
    final UUID conv = UUID.randomUUID();
    final UUID attId = UUID.randomUUID();
    final UUID sessionId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        mediaProps.getServing().setSignedUrlsEnabled(true);
        mediaProps.getServing().setSigningSecret("test-secret-test-secret-test-secret");
        signer = new MediaSignedUrlService(mediaProps);
        service = new ChatAttachmentService(props, store, guard, uploads, ingest, processor, events, storage, signer, rateLimiter, new SimpleMeterRegistry());
        when(guard.requireSender(conv, user)).thenReturn(new ChatMembershipGuard.Access(null, null, null, null));
        when(guard.canView(conv, user)).thenReturn(true);
        when(guard.canView(eq(conv), eq(other))).thenReturn(true);
        when(uploads.init(any(), anyString(), anyString(), any(), anyLong()))
                .thenReturn(new UploadSessionService.InitResult(sessionId, 1_048_576, 3, Instant.now().plusSeconds(3600)));
        when(storage.getPublicUrl(anyString())).thenAnswer(i -> "/api/v1/media/" + i.getArgument(0));
        when(storage.getPreSignedUrl(anyString(), anyInt())).thenAnswer(i -> "https://r2.example/" + i.getArgument(0) + "?X-Amz-Expires=" + i.getArgument(1));
    }

    private DeclareRequest req(String kind, String name, long size) { return new DeclareRequest(conv, kind, name, "application/octet-stream", size, null); }

    private AppException expect(Runnable r) {
        return (AppException) catchThrowable(r);
    }
    private static Throwable catchThrowable(Runnable r) { try { r.run(); return null; } catch (Throwable t) { return t; } }

    // ── declare ─────────────────────────────────────────────────────────────

    @Test void declareCreatesARowAnUploadSessionAndReturnsTheSanitizedName() {
        var res = service.declare(user, req("FILE", "re‮port.pdf", 2_000_000));
        assertThat(res.fileName()).isEqualTo("report.pdf");
        assertThat(res.sessionId()).isEqualTo(sessionId);
        assertThat(res.totalChunks()).isEqualTo(3);
        assertThat(res.chunkUrlTemplate()).isEqualTo("/api/v1/uploads/sessions/" + sessionId + "/chunks/{index}");
        verify(uploads).init(eq(user), eq("DOCUMENT"), eq("report.pdf"), any(), eq(2_000_000L));
        verify(store).insertDeclared(any(), eq(user), eq(conv), eq(AttachmentKind.FILE), eq("report.pdf"), any(), eq(2_000_000L), eq(sessionId), eq(true));
        verify(rateLimiter).check(eq("chat-upload"), eq(user), anyInt(), any(Duration.class));
        verify(guard).requireSender(conv, user);
    }

    @Test void voiceUsesTheVoiceSurfaceAndPhotosTheChatSurface() {
        service.declare(user, req("VOICE", "v.m4a", 100_000));
        verify(uploads).init(eq(user), eq(MediaSurface.VOICE.name()), anyString(), any(), anyLong());
        service.declare(user, req("IMAGE", "p.jpg", 100_000));
        verify(uploads).init(eq(user), eq(MediaSurface.CHAT_MEDIA.name()), anyString(), any(), anyLong());
    }

    @Test void anOversizeFileIs413WithTheLimitAndTheReceivedSize() {
        AppException e = expect(() -> service.declare(user, req("FILE", "big.pdf", 60L * 1024 * 1024)));
        assertThat(e.getStatus().value()).isEqualTo(413);
        assertThat(e.getErrorCode()).isEqualTo("CHAT_FILE_TOO_LARGE");
        assertThat(e.getDetails()).containsEntry("maxBytes", 52_428_800L).containsEntry("receivedBytes", 62_914_560L).containsEntry("i18nKey", "chat.upload.too_large");
        verifyNoInteractions(uploads);
        verify(store, never()).insertDeclared(any(), any(), any(), any(), any(), any(), anyLong(), any(), anyBoolean());
    }

    @Test void theSizeLimitsFollowTheKind() {
        assertThat(expect(() -> service.declare(user, req("IMAGE", "p.jpg", 26L * 1024 * 1024))).getErrorCode()).isEqualTo("CHAT_FILE_TOO_LARGE");   // photo 25 MB
        assertThat(expect(() -> service.declare(user, req("VIDEO", "v.mp4", 31_457_281L))).getErrorCode()).isEqualTo("CHAT_FILE_TOO_LARGE");          // video 30 MiB + 1
        assertThat(catchThrowable(() -> service.declare(user, req("VIDEO", "v.mp4", 31_457_280L)))).isNull();                                       // exactly 30 MiB is fine
    }

    @Test void blockedExtensionsAreRefusedBeforeAnyUploadStarts() {
        for (String name : new String[] {"setup.exe", "run.bat", "x.js", "app.apk", "evil‮fdp.exe"}) {
            AppException e = expect(() -> service.declare(user, req("FILE", name, 1000)));
            assertThat(e.getErrorCode()).as(name).isEqualTo(ChatFileTypePolicy.BLOCKED_TYPE);
        }
        verifyNoInteractions(uploads);
    }

    @Test void unknownKindsAndTooLongVoiceAreRefused() {
        assertThat(expect(() -> service.declare(user, req("HOLOGRAM", "x.bin", 10))).getErrorCode()).isEqualTo("CHAT_ATTACHMENT_KIND_INVALID");
        DeclareRequest longVoice = new DeclareRequest(conv, "VOICE", "v.m4a", "audio/mp4", 1000, 16 * 60 * 1000);
        assertThat(expect(() -> service.declare(user, longVoice)).getErrorCode()).isEqualTo("VOICE_TOO_LONG");
    }

    @Test void theDailyQuotaIsEnforcedWhenConfigured() {
        props.getLimits().setDailyQuotaBytes(10_000_000);
        when(store.bytesSince(eq(user), any())).thenReturn(9_500_000L);
        AppException e = expect(() -> service.declare(user, req("FILE", "a.pdf", 1_000_000)));
        assertThat(e.getErrorCode()).isEqualTo("CHAT_QUOTA_EXCEEDED");
        assertThat(e.getStatus().value()).isEqualTo(413);
        assertThat(catchThrowable(() -> service.declare(user, req("FILE", "a.pdf", 400_000)))).isNull();
    }

    @Test void aNonMemberIsRefusedAndNothingIsCreated() {
        when(guard.requireSender(conv, other)).thenThrow(new ForbiddenException("not a member", "NOT_A_MEMBER"));
        assertThatThrownBy(() -> service.declare(other, req("FILE", "a.pdf", 100))).isInstanceOf(ForbiddenException.class);
        verifyNoInteractions(uploads);
    }

    @Test void theFeatureFlagsSwitchUploadsAndVoiceOffWith404() {
        props.getFlags().setAttachments(false);
        AppException e = expect(() -> service.declare(user, req("FILE", "a.pdf", 100)));
        assertThat(e.getStatus().value()).isEqualTo(404);
        assertThat(e.getErrorCode()).isEqualTo(ChatFeature.CODE);
        props.getFlags().setAttachments(true);
        props.getFlags().setVoice(false);
        assertThat(expect(() -> service.declare(user, req("VOICE", "v.m4a", 100))).getErrorCode()).isEqualTo(ChatFeature.CODE);
        assertThat(catchThrowable(() -> service.declare(user, req("FILE", "a.pdf", 100)))).isNull();       // other kinds still work
    }

    // ── complete ────────────────────────────────────────────────────────────

    private ChatAttachment row(AttachmentState state, UUID uploader, String key, boolean downloadOnly, AttachmentKind kind) {
        return new ChatAttachment(attId, uploader, conv, null, kind, state, "report.pdf", "application/pdf", 500L, 500, null, key, null, UUID.randomUUID(),
                sessionId, null, null, false, null, null, null, null, null, 0, downloadOnly, OffsetDateTime.now(), OffsetDateTime.now(), null, null);
    }

    @Test void completeIngestsMovesToProcessingAndStartsTheProcessor() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.UPLOADING, user, null, true, AttachmentKind.FILE)));
        when(uploads.complete(user, sessionId)).thenReturn(new IngestResult(UUID.randomUUID(), MediaKind.FILE, "/api/v1/media/uploads/x", null, "uploads/x",
                Map.of(), null, null, null, 500L, "application/pdf", "report.pdf", false));
        when(store.markProcessing(any(), any(), any(), anyLong(), any(), any(), any(), any(), any())).thenReturn(true);
        service.complete(user, attId);
        verify(store).markProcessing(eq(attId), eq("uploads/x"), any(), eq(500L), eq("application/pdf"), isNull(), isNull(), isNull(), isNull());
        verify(processor).processAsync(attId);
    }

    @Test void completeIsIdempotentWhileProcessingOrReady() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.PROCESSING, user, "k", true, AttachmentKind.FILE)));
        assertThat(service.complete(user, attId).state()).isEqualTo("PROCESSING");
        verifyNoInteractions(uploads);
        verify(processor, never()).processAsync(any());
    }

    @Test void completeByAnotherUserIs404AndAPolicyRejectionBlocksTheAttachment() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.UPLOADING, user, null, true, AttachmentKind.FILE)));
        assertThatThrownBy(() -> service.complete(other, attId)).isInstanceOf(ResourceNotFoundException.class);
        when(uploads.complete(user, sessionId)).thenThrow(new ak.dev.nibras.app.common.exception.BadRequestException("blocked", "MEDIA_TYPE_BLOCKED"));
        assertThatThrownBy(() -> service.complete(user, attId)).isInstanceOf(ak.dev.nibras.app.common.exception.BadRequestException.class);
        verify(store).markBlocked(attId, "MEDIA_TYPE_BLOCKED", null);
    }

    // ── visibility and signed URLs ──────────────────────────────────────────

    @Test void receiversNeverSeeAnUploadBeforeItIsReady() {
        for (AttachmentState st : new AttachmentState[] {AttachmentState.UPLOADING, AttachmentState.PROCESSING, AttachmentState.FAILED, AttachmentState.BLOCKED, AttachmentState.DELETED}) {
            when(store.find(attId)).thenReturn(Optional.of(row(st, user, "k", false, AttachmentKind.FILE)));
            assertThatThrownBy(() -> service.get(other, attId)).as(st.name()).isInstanceOf(ResourceNotFoundException.class);
            assertThat(service.get(user, attId).state()).as("sender sees own " + st).isEqualTo(st.name());
        }
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.READY, user, "k", false, AttachmentKind.FILE)));
        assertThat(service.get(other, attId).state()).isEqualTo("READY");
    }

    @Test void aStrangerOrARemovedMemberGets404NotAHint() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.READY, user, "uploads/k", false, AttachmentKind.IMAGE)));
        UUID removed = UUID.randomUUID();
        when(guard.canView(conv, removed)).thenReturn(false);
        assertThatThrownBy(() -> service.url(removed, attId)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.get(removed, attId)).isInstanceOf(ResourceNotFoundException.class);
        assertThatThrownBy(() -> service.url(removed, UUID.randomUUID())).isInstanceOf(ResourceNotFoundException.class);   // unknown id: same answer
    }

    @Test void aMemberGetsAShortLivedSignedUrlAndADocumentIsForcedToDownload() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.READY, user, "uploads/doc.pdf", true, AttachmentKind.FILE)));
        var u = service.url(other, attId);
        assertThat(u.url()).startsWith("/api/v1/media/uploads/doc.pdf?dl=1&exp=").contains("&sig=");
        assertThat(u.downloadOnly()).isTrue();
        assertThat(u.expiresAt()).isBetween(Instant.now().plusSeconds(590), Instant.now().plusSeconds(610));
        long exp = Long.parseLong(u.url().replaceAll(".*[?&]exp=(\\d+).*", "$1"));
        String sig = u.url().replaceAll(".*[?&]sig=([^&]+).*", "$1");
        assertThat(signer.verify("uploads/doc.pdf", String.valueOf(exp), sig)).isTrue();
        assertThat(signer.verify("uploads/other.pdf", String.valueOf(exp), sig)).isFalse();      // bound to THIS object
    }

    @Test void presignedModeReturnsAStorageUrlWithTheConfiguredLifetime() {
        props.getAttachments().setUrlMode("PRESIGNED");
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.READY, user, "uploads/p.jpg", false, AttachmentKind.IMAGE)));
        assertThat(service.url(other, attId).url()).isEqualTo("https://r2.example/uploads/p.jpg?X-Amz-Expires=10");
    }

    @Test void aDeletedAttachmentIs410AndAPurgedOneIsUnavailable() {
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.DELETED, user, null, false, AttachmentKind.FILE)));
        assertThat(expect(() -> service.url(other, attId)).getStatus().value()).isEqualTo(410);
        when(store.find(attId)).thenReturn(Optional.of(row(AttachmentState.READY, user, null, false, AttachmentKind.FILE)));
        assertThat(expect(() -> service.url(other, attId)).getErrorCode()).isEqualTo("CHAT_ATTACHMENT_UNAVAILABLE");
    }

    @Test void urlByKeyFindsTheAttachmentInsideTheConversationOnly() {
        when(store.findByKey(conv, "uploads/k")).thenReturn(Optional.of(row(AttachmentState.READY, user, "uploads/k", false, AttachmentKind.IMAGE)));
        assertThat(service.urlByKey(other, conv, "uploads/k").url()).contains("uploads/k");
        when(store.findByKey(conv, "uploads/zzz")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.urlByKey(other, conv, "uploads/zzz")).isInstanceOf(ResourceNotFoundException.class);
    }

    // ── what a send needs ───────────────────────────────────────────────────

    private ChatAttachment ready(UUID id, UUID uploader, UUID conversation, Long messageId, AttachmentKind kind) {
        return new ChatAttachment(id, uploader, conversation, messageId, kind, AttachmentState.READY, "x", "m", 1L, 1, null, "k" + id, null, null, null,
                null, null, false, null, null, null, null, null, 0, false, OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now(), null);
    }

    @Test void aSendMayOnlyUseTheSendersOwnReadyUnsentAttachmentsOfThisConversation() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), d = UUID.randomUUID(), e = UUID.randomUUID();
        when(store.findAll(any())).thenReturn(List.of(
                ready(a, user, conv, null, AttachmentKind.IMAGE),
                ready(b, other, conv, null, AttachmentKind.IMAGE),                  // someone else's
                ready(c, user, UUID.randomUUID(), null, AttachmentKind.IMAGE),      // another conversation
                ready(d, user, conv, 77L, AttachmentKind.IMAGE),                    // already sent
                new ChatAttachment(e, user, conv, null, AttachmentKind.FILE, AttachmentState.PROCESSING, "x", "m", 1L, 1, null, "k", null, null, null,
                        null, null, false, null, null, null, null, null, 0, true, null, null, null, null)));
        assertThat(service.resolveForSend(user, conv, List.of(a), null)).hasSize(1);
        for (UUID bad : List.of(b, c, d, e)) {
            AppException ex = expect(() -> service.resolveForSend(user, conv, List.of(bad), null));
            assertThat(ex.getErrorCode()).isEqualTo("CHAT_ATTACHMENT_NOT_READY");           // one neutral answer for every case
        }
        assertThat(expect(() -> service.resolveForSend(user, conv, List.of(UUID.randomUUID()), null)).getErrorCode()).isEqualTo("CHAT_ATTACHMENT_NOT_READY");
    }

    @Test void limitsOnCountPhotosAndCaptionLengthApply() {
        List<UUID> ids = new java.util.ArrayList<>();
        List<ChatAttachment> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 11; i++) { UUID id = UUID.randomUUID(); ids.add(id); rows.add(ready(id, user, conv, null, AttachmentKind.IMAGE)); }
        when(store.findAll(any())).thenReturn(rows);
        assertThat(expect(() -> service.resolveForSend(user, conv, ids, null)).getErrorCode()).isEqualTo("CHAT_TOO_MANY_ATTACHMENTS");
        assertThat(catchThrowable(() -> service.resolveForSend(user, conv, ids.subList(0, 10), null))).isNull();
        props.getLimits().setPhotosPerSend(4);
        assertThat(expect(() -> service.resolveForSend(user, conv, ids.subList(0, 5), null)).getErrorCode()).isEqualTo("CHAT_TOO_MANY_PHOTOS");
        assertThat(expect(() -> service.resolveForSend(user, conv, ids.subList(0, 1), "x".repeat(1025))).getErrorCode()).isEqualTo("CHAT_CAPTION_TOO_LONG");
        assertThat(catchThrowable(() -> service.resolveForSend(user, conv, ids.subList(0, 1), "x".repeat(1024)))).isNull();
    }

    @Test void linkingSucceedsOnlyWhenEveryAttachmentWasClaimed() {
        ChatAttachment a = ready(UUID.randomUUID(), user, conv, null, AttachmentKind.FILE);
        when(store.linkToMessage(any(), eq(5L), eq(user), eq(conv), any())).thenReturn(1);
        assertThat(service.linkToMessage(List.of(a), 5L, user, conv, 0)).isTrue();
        when(store.linkToMessage(any(), eq(6L), eq(user), eq(conv), any())).thenReturn(0);   // someone raced us
        assertThat(service.linkToMessage(List.of(a), 6L, user, conv, 0)).isFalse();
    }

    @Test void disappearingMessagesStampAnExpiryOnTheAttachment() {
        ChatAttachment a = ready(UUID.randomUUID(), user, conv, null, AttachmentKind.FILE);
        when(store.linkToMessage(any(), anyLong(), any(), any(), any())).thenReturn(1);
        service.linkToMessage(List.of(a), 5L, user, conv, 86_400);
        var captor = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(store).linkToMessage(any(), eq(5L), eq(user), eq(conv), captor.capture());
        assertThat(captor.getValue()).isBetween(Instant.now().plusSeconds(86_390), Instant.now().plusSeconds(86_410));
    }

    @Test void deletingAMessageSchedulesFileRemovalAfterTheSafetyDelay() {
        when(store.markDeletedByMessage(eq(9L), any())).thenReturn(2);
        assertThat(service.deleteForMessage(9L)).isEqualTo(2);
        var captor = org.mockito.ArgumentCaptor.forClass(Instant.class);
        verify(store).markDeletedByMessage(eq(9L), captor.capture());
        assertThat(captor.getValue()).isBetween(Instant.now().plus(Duration.ofMinutes(59)), Instant.now().plus(Duration.ofMinutes(61)));
    }

    @Test void accountDeletionRemovesEveryFileOfTheUser() {
        when(store.deleteAllByUploader(eq(user), any())).thenReturn(List.of(ready(UUID.randomUUID(), user, conv, 1L, AttachmentKind.VOICE), ready(UUID.randomUUID(), user, conv, 2L, AttachmentKind.FILE)));
        assertThat(service.deleteAllForUser(user)).isEqualTo(2);
    }

    @Test void thumbnailKeysAreDerivedFromProxyUrls() {
        assertThat(ChatAttachmentService.keyFromUrl("/api/v1/media/media/abc/thumb.webp?x=1")).isEqualTo("media/abc/thumb.webp");
        assertThat(ChatAttachmentService.keyFromUrl("https://cdn.example.com/other")).isNull();
        assertThat(ChatAttachmentService.keyFromUrl(null)).isNull();
    }
}
