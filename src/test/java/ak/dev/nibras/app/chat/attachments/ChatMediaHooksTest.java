package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.cassandra.entity.MediaRef;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.dto.request.MediaRefDto;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.location.LiveLocationService;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.media.entity.MediaAsset;
import ak.dev.nibras.app.media.repository.MediaAssetRepository;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatMediaHooksTest {

    ChatMediaProperties props = new ChatMediaProperties();
    ChatAttachmentService attachments = mock(ChatAttachmentService.class);
    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    S3StorageService storage = mock(S3StorageService.class);
    MediaAssetRepository assets = mock(MediaAssetRepository.class);
    LiveLocationService live = mock(LiveLocationService.class);
    ViewOnceService viewOnce = mock(ViewOnceService.class);
    ChatMediaHooks hooks;

    final UUID sender = UUID.randomUUID();
    final UUID stranger = UUID.randomUUID();
    final UUID conv = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        hooks = new ChatMediaHooks(props, attachments, store, storage, assets, live, viewOnce);
        when(storage.getPublicUrl(anyString())).thenAnswer(i -> "/api/v1/media/" + i.getArgument(0));
    }

    private static MediaRefDto legacy(String kind, String key) {
        MediaRefDto d = new MediaRefDto();
        d.setKind(kind);
        d.setStorageKey(key);
        return d;
    }

    private static SendMessageRequest request(MessageType type, MediaRefDto... media) {
        SendMessageRequest r = new SendMessageRequest();
        r.setClientNonce("n");
        r.setType(type);
        r.setMedia(new ArrayList<>(List.of(media)));
        return r;
    }

    private static ChatAttachment att(UUID id, AttachmentKind kind) {
        return new ChatAttachment(id, UUID.randomUUID(), UUID.randomUUID(), null, kind, AttachmentState.READY, "voice.m4a", "audio/mp4", 4321L, 4321, "sha",
                "chat/voice/2026/12/" + id + ".m4a", "thumbs/t.webp", null, null, 7300, new byte[] {1, 2, 3}, false, 640, 480, null, "CLEAN", null, 0, kind.downloadOnly(),
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now(), null);
    }

    // ── media refs ──────────────────────────────────────────────────────────

    @Test void noMediaMeansNothingChanges() {
        assertThat(hooks.prepare(sender, conv, request(MessageType.TEXT), 1L, 0).usesAttachments()).isFalse();
    }

    @Test void aLegacyRefStillNeedsAKindAndAKey() {
        assertThatThrownBy(() -> hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy(null, "k")), 1L, 0)).isInstanceOf(ak.dev.nibras.app.common.exception.BadRequestException.class);
        assertThatThrownBy(() -> hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", " ")), 1L, 0)).isInstanceOf(ak.dev.nibras.app.common.exception.BadRequestException.class);
    }

    @Test void attachmentIdsBuildTheRefsFromTheServersOwnRecordNotTheClients() {
        UUID id = UUID.randomUUID();
        ChatAttachment a = att(id, AttachmentKind.VOICE);
        when(attachments.resolveForSend(eq(sender), eq(conv), eq(List.of(id)), any())).thenReturn(List.of(a));
        when(attachments.linkToMessage(any(), eq(5L), eq(sender), eq(conv), eq(86_400))).thenReturn(true);
        MediaRefDto d = new MediaRefDto();
        d.setAttachmentId(id);
        d.setStorageKey("someone-elses/secret.jpg");                      // the client lies about the key …
        d.setDurationMs(1);                                                // … and the duration
        d.setWaveform("AAAA");

        ChatMediaHooks.Prepared p = hooks.prepare(sender, conv, request(MessageType.TEXT, d), 5L, 86_400);

        assertThat(p.usesAttachments()).isTrue();
        MediaRef ref = p.refs().get(0);
        assertThat(ref.getStorageKey()).isEqualTo(a.storageKey());                               // the server's key
        assertThat(ref.getDurationMs()).isEqualTo(7300);                                         // the server's measurement
        assertThat(ref.getWaveform()).isEqualTo(Base64.getEncoder().encodeToString(new byte[] {1, 2, 3}));
        assertThat(ref.getKind()).isEqualTo("VOICE");
        assertThat(ref.getMime()).isEqualTo("audio/mp4");
        assertThat(ref.getUrl()).isEqualTo("/api/v1/media/" + a.storageKey());
        assertThat(ref.getThumbnailUrl()).isEqualTo("/api/v1/media/thumbs/t.webp");
        assertThat(p.typeOverride()).isEqualTo(MessageType.VOICE);                                // a TEXT-typed send becomes a VOICE message
    }

    // ── BF1 ──
    @Test void everyRefCarriesItsAttachmentIdAndViewOnceGoesThroughTheService() {
        UUID id = UUID.randomUUID();
        ChatAttachment a = att(id, AttachmentKind.VOICE);
        when(attachments.resolveForSend(eq(sender), eq(conv), eq(List.of(id)), any())).thenReturn(List.of(a));
        when(attachments.linkToMessage(any(), eq(6L), eq(sender), eq(conv), eq(0))).thenReturn(true);
        ChatAttachment vo = new ChatAttachment(a.id(), a.uploaderId(), a.conversationId(), a.messageId(), a.kind(), a.state(),
                a.displayName(), a.mimeType(), a.sizeBytes(), a.declaredSizeBytes(), a.sha256(), "chat-private/view-once/" + id + ".m4a",
                null, a.assetId(), a.uploadSessionId(), a.durationMs(), a.waveform(), a.noSound(), a.width(), a.height(), a.blurhash(),
                a.scanResult(), a.failCode(), a.attempts(), a.downloadOnly(), a.createdAt(), a.updatedAt(), a.readyAt(), a.deletedAt(),
                true, null);
        when(viewOnce.prepare(eq(sender), eq(conv), eq(List.of(a)))).thenReturn(List.of(vo));
        MediaRefDto d = new MediaRefDto();
        d.setAttachmentId(id);
        SendMessageRequest req = request(MessageType.TEXT, d);
        req.setViewOnce(true);

        ChatMediaHooks.Prepared p = hooks.prepare(sender, conv, req, 6L, 0);

        MediaRef ref = p.refs().get(0);
        assertThat(ref.getAttachmentId()).isEqualTo(id);
        assertThat(ref.getViewOnce()).isTrue();
        verify(viewOnce).prepare(sender, conv, List.of(a));
    }

    @Test void viewOnceWithoutAnUploadedAttachmentIsRefusedNotSilentlyIgnored() {
        SendMessageRequest none = request(MessageType.TEXT);
        none.setViewOnce(true);
        assertThatThrownBy(() -> hooks.prepare(sender, conv, none, 7L, 0))
                .isInstanceOf(ak.dev.nibras.app.common.exception.BadRequestException.class).hasMessageContaining("view once");
        SendMessageRequest legacy = request(MessageType.IMAGE, legacy("IMAGE", "media/x.jpg"));
        legacy.setViewOnce(true);
        assertThatThrownBy(() -> hooks.prepare(sender, conv, legacy, 8L, 0))
                .isInstanceOf(ak.dev.nibras.app.common.exception.BadRequestException.class);
        verifyNoInteractions(viewOnce);
    }

    @Test void aViewOnceMessageCannotBeForwarded() {
        ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity src = new ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity();
        src.setType("IMAGE");
        src.setMedia(List.of(MediaRef.builder().kind("IMAGE").viewOnce(true).build()));
        assertThatThrownBy(() -> hooks.assertForwardable(src)).hasMessageContaining("view-once");
    }

    @Test void anExplicitMessageTypeIsNotOverridden() {
        UUID id = UUID.randomUUID();
        when(attachments.resolveForSend(any(), any(), any(), any())).thenReturn(List.of(att(id, AttachmentKind.FILE)));
        when(attachments.linkToMessage(any(), anyLong(), any(), any(), anyInt())).thenReturn(true);
        MediaRefDto d = new MediaRefDto();
        d.setAttachmentId(id);
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, d), 5L, 0).typeOverride()).isNull();
    }

    @Test void audioFilesBecomeTheAudioKindOfTheExistingModel() {
        UUID id = UUID.randomUUID();
        when(attachments.resolveForSend(any(), any(), any(), any())).thenReturn(List.of(att(id, AttachmentKind.AUDIO_FILE)));
        when(attachments.linkToMessage(any(), anyLong(), any(), any(), anyInt())).thenReturn(true);
        MediaRefDto d = new MediaRefDto();
        d.setAttachmentId(id);
        assertThat(hooks.prepare(sender, conv, request(null, d), 5L, 0).refs().get(0).getKind()).isEqualTo("AUDIO");
    }

    @Test void mixingAttachmentIdsWithRawKeysIsRefused() {
        MediaRefDto withId = new MediaRefDto();
        withId.setAttachmentId(UUID.randomUUID());
        AppException e = (AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class,
                () -> hooks.prepare(sender, conv, request(MessageType.IMAGE, withId, legacy("IMAGE", "k")), 1L, 0));
        assertThat(e.getErrorCode()).isEqualTo("CHAT_MEDIA_MIXED_REFS");
    }

    @Test void aLostLinkRaceRefusesTheSend() {
        UUID id = UUID.randomUUID();
        when(attachments.resolveForSend(any(), any(), any(), any())).thenReturn(List.of(att(id, AttachmentKind.FILE)));
        when(attachments.linkToMessage(any(), anyLong(), any(), any(), anyInt())).thenReturn(false);
        MediaRefDto d = new MediaRefDto();
        d.setAttachmentId(id);
        AppException e = (AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepare(sender, conv, request(MessageType.FILE, d), 5L, 0));
        assertThat(e.getErrorCode()).isEqualTo("CHAT_ATTACHMENT_NOT_READY");
    }

    @Test void theAttachmentFlagOffRestoresTheExactLegacyBehaviour() {
        props.getFlags().setAttachments(false);
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "media/" + UUID.randomUUID() + "/x.webp")), 1L, 0).usesAttachments()).isFalse();
        verifyNoInteractions(assets);                                       // no ownership lookup, no change
        MediaRefDto withId = new MediaRefDto();
        withId.setAttachmentId(UUID.randomUUID());
        assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepare(sender, conv, request(MessageType.IMAGE, withId), 1L, 0))).getStatus().value()).isEqualTo(404);
    }

    // ── legacy ownership policy ─────────────────────────────────────────────

    private void asset(UUID assetId, UUID owner) {
        MediaAsset a = mock(MediaAsset.class);
        when(a.getOwnerId()).thenReturn(owner);
        when(assets.findById(assetId)).thenReturn(Optional.of(a));
    }

    @Test void anotherUsersMediaAssetCannotBeAttachedToMyMessage() {
        UUID assetId = UUID.randomUUID();
        asset(assetId, stranger);
        assertThatThrownBy(() -> hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "media/" + assetId + "/feed.webp")), 1L, 0))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test void myOwnAssetsAndUnknownKeysPassUnderTheDefaultPolicy() {
        UUID assetId = UUID.randomUUID();
        asset(assetId, sender);
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "media/" + assetId + "/feed.webp")), 1L, 0).usesAttachments()).isFalse();
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "chat/legacy/old-key.jpg")), 1L, 0).usesAttachments()).isFalse();
        when(assets.findById(any())).thenReturn(Optional.empty());                          // an asset row that no longer exists: not judged here
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "media/" + UUID.randomUUID() + "/x.webp")), 1L, 0).usesAttachments()).isFalse();
    }

    @Test void theThumbnailKeyIsCheckedToo() {
        UUID mine = UUID.randomUUID(), theirs = UUID.randomUUID();
        asset(mine, sender);
        asset(theirs, stranger);
        MediaRefDto d = legacy("IMAGE", "media/" + mine + "/feed.webp");
        d.setThumbnailKey("media/" + theirs + "/thumb.webp");
        assertThatThrownBy(() -> hooks.prepare(sender, conv, request(MessageType.IMAGE, d), 1L, 0)).isInstanceOf(ForbiddenException.class);
    }

    @Test void theDenyPolicyDemandsUploadedAttachments() {
        props.getAttachments().setLegacyRefs("DENY");
        AppException e = (AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class,
                () -> hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "any/key.jpg")), 1L, 0));
        assertThat(e.getErrorCode()).isEqualTo("CHAT_ATTACHMENT_REQUIRED");
    }

    @Test void theAllowPolicyIsTheOldBehaviourExactly() {
        props.getAttachments().setLegacyRefs("ALLOW");
        UUID assetId = UUID.randomUUID();
        assertThat(hooks.prepare(sender, conv, request(MessageType.IMAGE, legacy("IMAGE", "media/" + assetId + "/x.webp")), 1L, 0).usesAttachments()).isFalse();
        verifyNoInteractions(assets);
    }

    // ── locations ───────────────────────────────────────────────────────────

    private static LocationDto pin(double lat, double lng) {
        LocationDto d = new LocationDto();
        d.setLatitude(lat);
        d.setLongitude(lng);
        return d;
    }

    @Test void aStaticPinIsValidatedAndNormalised() {
        LocationDto in = pin(36.191234, 44.009876);
        in.setName("Citadel‮ of Erbil");
        in.setAddress("  Erbil \u0007 Iraq ");
        in.setMocked(false);
        LocationDto out = hooks.prepareLocation(MessageType.LOCATION, in);
        assertThat(out.getLatitude()).isEqualTo(36.191234);
        assertThat(out.getName()).isEqualTo("Citadel of Erbil");              // hidden direction override removed
        assertThat(out.getAddress()).isEqualTo("Erbil  Iraq");
        assertThat(out.isLive()).isFalse();
    }

    @Test void approximateRoundsToAboutOneHundredMetres() {
        LocationDto in = pin(36.191234, 44.009876);
        in.setApproximate(true);
        LocationDto out = hooks.prepareLocation(MessageType.LOCATION, in);
        assertThat(out.getLatitude()).isEqualTo(36.191);
        assertThat(out.getLongitude()).isEqualTo(44.010);
        assertThat(out.getApproximate()).isTrue();
    }

    @Test void impossibleOrMissingCoordinatesAreRefused() {
        for (LocationDto bad : new LocationDto[] {pin(91, 0), pin(0, 181), new LocationDto()}) {
            AppException e = (AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LOCATION, bad));
            assertThat(e.getErrorCode()).isEqualTo("LOCATION_INVALID_COORDINATES");
        }
        LocationDto badAccuracy = pin(1, 1);
        badAccuracy.setAccuracyMeters(-5.0);
        assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LOCATION, badAccuracy))).getErrorCode()).isEqualTo("LOCATION_INVALID_ACCURACY");
    }

    @Test void aSpoofedPinIsMarkedUnverifiedOrBlockedByPolicyAndTheFlagIsNeverStored() throws Exception {
        LocationDto in = pin(1, 1);
        in.setMocked(true);
        LocationDto out = hooks.prepareLocation(MessageType.LOCATION, in);
        assertThat(out.getUnverified()).isTrue();
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(out);
        assertThat(json).doesNotContain("mocked");                           // request-only field never reaches storage or responses

        props.getLocation().setMockPolicy("BLOCK");
        assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LOCATION, in))).getErrorCode()).isEqualTo("LOCATION_MOCKED");
    }

    @Test void theOldLiveFlagOnAPlainLocationMessageIsRedirectedToTheSessionApi() {
        LocationDto in = pin(1, 1);
        in.setLive(true);
        AppException e = (AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LOCATION, in));
        assertThat(e.getErrorCode()).isEqualTo("LIVE_LOCATION_USE_SESSION_API");
        props.getFlags().setLiveLocation(false);                              // flag off: legacy behaviour, untouched
        assertThat(hooks.prepareLocation(MessageType.LOCATION, in).isLive()).isTrue();
    }

    @Test void aLiveHandleMessageCanOnlyComeFromTheLiveService() {
        LocationDto handle = new LocationDto();
        handle.setLive(true);
        handle.setSessionId(UUID.randomUUID());
        // a client that posts type LIVE_LOCATION through the ordinary send endpoint is refused
        assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LIVE_LOCATION, handle))).getErrorCode())
                .isEqualTo("LIVE_LOCATION_USE_SESSION_API");
        // … and so is a forged session id even while another send's scope is open
        try (ChatMediaHooks.LiveScope ignored = ChatMediaHooks.liveScope(UUID.randomUUID())) {
            assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LIVE_LOCATION, handle))).getErrorCode())
                    .isEqualTo("LIVE_LOCATION_USE_SESSION_API");
        }
        try (ChatMediaHooks.LiveScope ignored = ChatMediaHooks.liveScope(handle.getSessionId())) {
            assertThat(hooks.prepareLocation(MessageType.LIVE_LOCATION, handle)).isSameAs(handle);
        }
        // the scope is gone after the block
        assertThat(((AppException) org.junit.jupiter.api.Assertions.assertThrows(AppException.class, () -> hooks.prepareLocation(MessageType.LIVE_LOCATION, handle))).getErrorCode())
                .isEqualTo("LIVE_LOCATION_USE_SESSION_API");
    }

    @Test void otherMessageTypesPassThroughUntouched() {
        LocationDto d = pin(1, 1);
        assertThat(hooks.prepareLocation(MessageType.TEXT, d)).isSameAs(d);
        assertThat(hooks.prepareLocation(MessageType.LOCATION, null)).isNull();
    }

    // ── forward / delete ────────────────────────────────────────────────────

    private static MessageByIdEntity msg(String type, String locationJson, List<MediaRef> media) {
        MessageByIdEntity m = mock(MessageByIdEntity.class);
        when(m.getType()).thenReturn(type);
        when(m.getLocation()).thenReturn(locationJson);
        when(m.getMedia()).thenReturn(media);
        return m;
    }

    @Test void aLiveLocationCanNeverBeForwardedButAStaticPinCan() {
        assertThatThrownBy(() -> hooks.assertForwardable(msg("LIVE_LOCATION", "{\"live\":true}", null))).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> hooks.assertForwardable(msg("LOCATION", "{\"live\":true,\"livePeriodSeconds\":900}", null))).isInstanceOf(AppException.class);
        hooks.assertForwardable(msg("LOCATION", "{\"latitude\":1.0,\"longitude\":2.0,\"live\":false}", null));
        hooks.assertForwardable(msg("TEXT", null, null));
    }

    @Test void forwardingByReferenceCreatesOneRowPerObjectForTheTargetConversation() {
        ChatAttachment a = att(UUID.randomUUID(), AttachmentKind.IMAGE);
        MediaRef r1 = MediaRef.builder().storageKey(a.storageKey()).build();
        when(store.findByKeys(any())).thenReturn(List.of(a, a));            // original row + a previous reference row, same object
        UUID target = UUID.randomUUID(), forwarder = UUID.randomUUID();
        hooks.onForward(msg("IMAGE", null, List.of(r1)), 99L, forwarder, target, 0);
        verify(store, times(1)).insertReference(eq(a), any(UUID.class), eq(forwarder), eq(target), eq(99L), isNull());
    }

    @Test void deletingAMessageCleansUpFilesAndEndsALiveShare() {
        hooks.onMessageDeleted(42L);
        verify(attachments).deleteForMessage(42L);
        verify(live).endByMessage(42L);
        doThrow(new RuntimeException("boom")).when(attachments).deleteForMessage(43L);
        hooks.onMessageDeleted(43L);                                         // never throws into the delete flow
    }

    @Test void aFailedSendFreesTheAttachments() {
        hooks.unlink(5L);
        verify(store).unlinkMessage(5L);
        doThrow(new RuntimeException("db")).when(store).unlinkMessage(6L);
        hooks.unlink(6L);
    }
}
