package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.dto.response.MediaRefResponse;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageOptimizationProperties;
import ak.dev.nibras.app.media.image.ImageStore;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import ak.dev.nibras.app.media.image.ImageStore.StoredVariant;
import ak.dev.nibras.app.research.service.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** BF3: optimized variants of chat photos — signed per request, only in ACTIVE, only when displayable. */
class ChatImageVariantsTest {

    final UUID asset = UUID.randomUUID();
    ImageStore images;
    ImageOptimizationProperties imageProps;
    ChatMediaProperties chatProps;
    S3StorageService storage;
    ChatImageVariants service;

    @BeforeEach
    void setUp() {
        images = mock(ImageStore.class);
        imageProps = new ImageOptimizationProperties();
        imageProps.setMode("ACTIVE");
        chatProps = new ChatMediaProperties();
        storage = mock(S3StorageService.class);
        when(storage.getPreSignedUrl(any(), anyInt())).thenAnswer(i -> "https://r2.test/" + i.getArgument(0) + "?sig=1");
        service = new ChatImageVariants(images, imageProps, chatProps, storage);
    }

    private ImageRow row(Status s) {
        return new ImageRow(asset, UUID.randomUUID(), "CHAT_MEDIA", "UPLOAD", "originals/x", null, 1L, "jpeg", "image/jpeg",
                1600, 1200, false, false, "PHOTO", "thumbhash", "HBkSHYSIeHiPiHh8eJd4eTN0EEQG", "#1a2b3c", null, null, s, 1, "cfg",
                null, null, 0, null, null);
    }

    private static StoredVariant sv(String variant, String format) {
        return new StoredVariant(UUID.randomUUID(), variant, format, "image/" + format, 640, 480, 100, 70, false, 4, "ssim", 96.0,
                false, null, null, "chat-private/images/a/v1/" + variant.toLowerCase() + "." + format, 1);
    }

    @Test @DisplayName("ACTIVE + displayable: opt* keys signed per request, thumbhash, dominant colour and size")
    void active() {
        when(images.findAll(anyCollection())).thenReturn(List.of(row(Status.READY)));
        when(images.currentVariants(anyCollection())).thenReturn(Map.of(asset, List.of(sv("MEDIUM", "webp"), sv("THUMB2X", "avif"), sv("SHARE", "jpeg"))));
        var o = service.forAssets(Set.of(asset)).get(asset);
        assertThat(o.variants()).containsOnlyKeys("optMediumWebp", "optThumb2xAvif", "optShareJpeg");
        assertThat(o.variants().get("optMediumWebp")).isEqualTo("https://r2.test/chat-private/images/a/v1/medium.webp?sig=1");
        assertThat(o.thumbhash()).isEqualTo("HBkSHYSIeHiPiHh8eJd4eTN0EEQG");
        assertThat(o.dominantColor()).isEqualTo("#1a2b3c");
        assertThat(o.width()).isEqualTo(1600);
        int minutes = (chatProps.getAttachments().getUrlTtlSeconds() + 59) / 60;
        verify(storage, times(3)).getPreSignedUrl(any(), eq(Math.max(1, minutes)));
        verify(storage, never()).getPublicUrl(any());
    }

    @Test @DisplayName("SHADOW and OFF expose nothing; no query is even made")
    void notActive() {
        for (String mode : new String[]{"SHADOW", "OFF"}) {
            imageProps.setMode(mode);
            assertThat(service.forAssets(Set.of(asset))).isEmpty();
        }
        verifyNoInteractions(images, storage);
    }

    @Test @DisplayName("not displayable yet (FAST lane pending, failed, rejected): the original stays the only file")
    void notDisplayable() {
        for (Status s : new Status[]{Status.UPLOADED, Status.PROCESSING, Status.FAILED, Status.REJECTED}) {
            when(images.findAll(anyCollection())).thenReturn(List.of(row(s)));
            when(images.currentVariants(anyCollection())).thenReturn(Map.of(asset, List.of(sv("MEDIUM", "webp"))));
            assertThat(service.forAssets(Set.of(asset))).as(s.name()).isEmpty();
        }
    }

    @Test @DisplayName("a storage or database failure degrades to no variants, never to an error")
    void failureIsQuiet() {
        when(images.findAll(anyCollection())).thenThrow(new IllegalStateException("db down"));
        assertThat(service.forAssets(Set.of(asset))).isEmpty();
    }

    @Test @DisplayName("resolver: only READY, non-view-once photos get variants; deleted/blocked/view-once never do")
    void resolverEligibility() {
        UUID conv = UUID.randomUUID(), uploader = UUID.randomUUID();
        ChatAttachment ready = att(UUID.randomUUID(), conv, uploader, AttachmentState.READY, false);
        ChatAttachment vo = att(UUID.randomUUID(), conv, uploader, AttachmentState.READY, true);
        ChatAttachment blocked = att(UUID.randomUUID(), conv, uploader, AttachmentState.BLOCKED, false);
        assertThat(ChatMediaStateResolver.eligibleForVariants(ready)).isTrue();
        assertThat(ChatMediaStateResolver.eligibleForVariants(vo)).isFalse();
        assertThat(ChatMediaStateResolver.eligibleForVariants(blocked)).isFalse();

        var opt = new ChatImageVariants.Optimized(Map.of("optMediumWebp", "https://r2.test/m?sig=1"), "TH", "#000000", 10, 20);
        Map<UUID, ChatImageVariants.Optimized> byAsset = Map.of(ready.assetId(), opt, vo.assetId(), opt, blocked.assetId(), opt);
        Map<UUID, ChatAttachment> byId = Map.of(ready.id(), ready, vo.id(), vo, blocked.id(), blocked);
        List<MediaRefResponse> out = ChatMediaStateResolver.enrichMedia(List.of(ref(ready.id(), false), ref(vo.id(), true), ref(blocked.id(), false)),
                byId, Map.of(), byAsset);
        assertThat(out.get(0).variants()).containsEntry("optMediumWebp", "https://r2.test/m?sig=1");
        assertThat(out.get(0).thumbhash()).isEqualTo("TH");
        assertThat(out.get(1).variants()).isNull();
        assertThat(out.get(1).thumbhash()).isNull();
        assertThat(out.get(2).variants()).isNull();
        assertThat(out.get(2).url()).isNull();
        assertThat(out.get(2).thumbhash()).isNull();
    }

    private static ChatAttachment att(UUID id, UUID conv, UUID uploader, AttachmentState state, boolean viewOnce) {
        OffsetDateTime now = OffsetDateTime.now();
        return new ChatAttachment(id, uploader, conv, 1L, AttachmentKind.IMAGE, state, "p.jpg", "image/jpeg", 10L, 10L, null,
                "media/k.jpg", null, UUID.randomUUID(), null, null, null, false, 100, 100, null, null, null, 0, false,
                now, now, now, null, viewOnce, null);
    }

    private static MediaRefResponse ref(UUID attachmentId, boolean viewOnce) {
        return new MediaRefResponse("IMAGE", viewOnce ? null : "media/k.jpg", viewOnce ? null : "/api/v1/media/media/k.jpg",
                null, null, "image/jpeg", 10L, null, null, null, null, "k.jpg", null, attachmentId, null, viewOnce ? Boolean.TRUE : null, null);
    }
}
