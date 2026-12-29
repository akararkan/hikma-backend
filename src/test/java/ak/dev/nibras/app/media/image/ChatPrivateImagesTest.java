package ak.dev.nibras.app.media.image;

import ak.dev.nibras.app.media.image.ImageModel.JobMessage;
import ak.dev.nibras.app.media.image.ImageModel.ResultMessage;
import ak.dev.nibras.app.media.image.ImageModel.Status;
import ak.dev.nibras.app.media.image.ImageModel.VariantResult;
import ak.dev.nibras.app.media.image.ImageStore.ImageRow;
import ak.dev.nibras.app.media.image.ImageStore.StoredVariant;
import ak.dev.nibras.app.media.repository.MediaRenditionRepository;
import ak.dev.nibras.app.media.service.MediaCdnRewriter;
import ak.dev.nibras.app.research.service.S3StorageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** BF3: chat photos go through the image pipeline but their derived files stay private. */
class ChatPrivateImagesTest {

    final UUID id = UUID.randomUUID();

    private static ImageRow row(UUID id, String surface, Status status) {
        return new ImageRow(id, UUID.randomUUID(), surface, "UPLOAD", "originals/x", null, 1000L, "jpeg", "image/jpeg",
                1600, 1200, false, false, "PHOTO", "thumbhash", "AAAA", "#002147", null, null, status, 1, "cfg", null, null, 0,
                null, null);
    }

    private static VariantResult v(String variant, String format, String key) {
        return new VariantResult(variant, format, "image/" + format, 640, 480, 12_345, 70, false, 4, "ssim",
                BigDecimal.valueOf(96.5), false, null, key, 12);
    }

    private static ResultMessage ok(UUID id, List<VariantResult> vs) {
        return ImageTestSupport.ok(id, "FAST", 1, "cfg", vs);
    }

    @Test @DisplayName("keys: chat media → chat-private/images/, every other surface → images/")
    void prefixes() {
        assertThat(ImageKeys.variantPrefixFor("CHAT_MEDIA")).isEqualTo("chat-private/images/");
        assertThat(ImageKeys.variantPrefixFor("chat_media")).isEqualTo("chat-private/images/");
        for (String s : new String[]{"POST_MEDIA", "STORY", "AVATAR", null, ""}) {
            assertThat(ImageKeys.variantPrefixFor(s)).isEqualTo("images/");
        }
        assertThat(ImageKeys.expectedVariantDir("CHAT_MEDIA", id, 3)).isEqualTo("chat-private/images/" + id + "/v3/");
        assertThat(ImageKeys.variantKey("chat-private/images/", id, 2, ImageModel.Variant.THUMB2X, ImageModel.Format.WEBP))
                .isEqualTo("chat-private/images/" + id + "/v2/thumb@2x.webp");
        assertThat(ImageKeys.isPrivate("chat-private/images/" + id + "/v1/medium.webp")).isTrue();
        assertThat(ImageKeys.isPrivate("originals/2026/12/" + id + "/source.jpg")).isTrue();
        assertThat(ImageKeys.isPrivate("images/" + id + "/v1/medium.webp")).isFalse();
    }

    @Test @DisplayName("job message: the worker is told the private prefix for a chat photo, public otherwise; JSON carries it")
    void jobMessagePrefix() throws Exception {
        JobMessage chat = new JobMessage(id, UUID.randomUUID(), "FAST", "originals/x", null, 1, "cfg", "CHAT_MEDIA", null, "UPLOAD", 0, Map.of());
        JobMessage post = new JobMessage(id, UUID.randomUUID(), "FAST", "originals/x", null, 1, "cfg", "POST_MEDIA", null, "UPLOAD", 0, Map.of());
        assertThat(chat.variantPrefix()).isEqualTo("chat-private/images/");
        assertThat(post.variantPrefix()).isEqualTo("images/");
        assertThat(new ObjectMapper().writeValueAsString(chat)).contains("\"variantPrefix\":\"chat-private/images/\"");
    }

    @Test @DisplayName("results: a chat photo's variants reported under public images/ are dropped; private ones are stored")
    void resultKeysGuarded() {
        ImageStore store = mock(ImageStore.class);
        when(store.find(id)).thenReturn(Optional.of(row(id, "CHAT_MEDIA", Status.UPLOADED)));
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        ImageResultService service = new ImageResultService(store, props, renditions, mock(S3StorageService.class), new SimpleMeterRegistry());

        String priv = "chat-private/images/" + id + "/v1/";
        VariantResult goodThumb = v("THUMB", "webp", priv + "thumb.webp");
        VariantResult leaked = v("MEDIUM", "webp", "images/" + id + "/v1/medium.webp");
        VariantResult traversal = v("LARGE", "webp", priv + "../../images/" + id + "/large.webp");
        service.apply(ok(id, List.of(goodThumb, leaked, traversal)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<VariantResult>> c = ArgumentCaptor.forClass(List.class);
        verify(store).upsertVariants(eq(id), eq(1), any(), c.capture());
        assertThat(c.getValue()).extracting(VariantResult::storageKey).containsExactly(priv + "thumb.webp");
    }

    @Test @DisplayName("results: a public image may not report chat-private keys either")
    void publicRowRejectsPrivateKeys() {
        ImageStore store = mock(ImageStore.class);
        when(store.find(id)).thenReturn(Optional.of(row(id, "POST_MEDIA", Status.UPLOADED)));
        ImageResultService service = new ImageResultService(store, new ImageOptimizationProperties(), mock(MediaRenditionRepository.class),
                mock(S3StorageService.class), new SimpleMeterRegistry());
        service.apply(ok(id, List.of(v("THUMB", "webp", "chat-private/images/" + id + "/v1/thumb.webp"))));
        verify(store).upsertVariants(eq(id), eq(1), any(), eq(List.of()));
    }

    @Test @DisplayName("ACTIVE: a displayable chat photo is NEVER mirrored into the public rendition table")
    void noPublicMirrorForChat() {
        ImageStore store = mock(ImageStore.class);
        when(store.find(id)).thenReturn(Optional.of(row(id, "CHAT_MEDIA", Status.UPLOADED)));
        String priv = "chat-private/images/" + id + "/v1/";
        List<VariantResult> fast = List.of(v("THUMB", "webp", priv + "thumb.webp"), v("MEDIUM", "webp", priv + "medium.webp"),
                v("LARGE", "webp", priv + "large.webp"));
        when(store.variants(eq(id), anyInt())).thenReturn(fast.stream().map(x -> new StoredVariant(UUID.randomUUID(), x.variant(),
                x.format(), x.mime(), x.width(), x.height(), x.sizeBytes(), x.quality(), x.lossless(), x.effort(), x.metric(), 96.5,
                false, null, null, x.storageKey(), 1)).toList());
        when(store.cas(any(), any(), any(), any(), any(), anyInt())).thenReturn(true);
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        MediaRenditionRepository renditions = mock(MediaRenditionRepository.class);
        ImageResultService service = new ImageResultService(store, props, renditions, mock(S3StorageService.class), new SimpleMeterRegistry());

        assertThat(service.apply(ok(id, fast))).contains(Status.READY);
        verifyNoInteractions(renditions);
        verify(store).upsertVariants(eq(id), eq(1), any(), anyList());
    }

    @Test @DisplayName("view: the owner's image view signs private variant URLs and never builds a public proxy URL for them")
    void viewSignsPrivate() {
        ImageStore store = mock(ImageStore.class);
        UUID owner = UUID.randomUUID();
        ImageRow r = new ImageRow(id, owner, "CHAT_MEDIA", "UPLOAD", "originals/x", null, 1000L, "jpeg", "image/jpeg",
                1600, 1200, false, false, "PHOTO", null, null, null, null, null, Status.READY, 1, "cfg", null, null, 0, null, null);
        when(store.find(id)).thenReturn(Optional.of(r));
        when(store.variants(id, 1)).thenReturn(List.of(new StoredVariant(UUID.randomUUID(), "MEDIUM", "webp", "image/webp", 640, 480,
                1000, 70, false, 4, "ssim", 96.0, false, null, null, "chat-private/images/" + id + "/v1/medium.webp", 1)));
        S3StorageService storage = mock(S3StorageService.class);
        when(storage.getPreSignedUrl(any(), anyInt())).thenReturn("https://r2.test/signed?X-Amz-Signature=abc");
        ImageOptimizationProperties props = new ImageOptimizationProperties();
        props.setMode("ACTIVE");
        ImageViewService view = new ImageViewService(store, storage, mock(MediaCdnRewriter.class), props);

        var out = view.view(id, owner, false);
        assertThat(out.variants().get("medium").sources().get(0).url()).isEqualTo("https://r2.test/signed?X-Amz-Signature=abc");
        verify(storage, never()).getPublicUrl(any());
    }
}
