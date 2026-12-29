package ak.dev.nibras.app.sharing;

import ak.dev.nibras.app.chat.dto.request.ShareRefDto;
import ak.dev.nibras.app.chat.dto.response.ShareCardResponse;
import ak.dev.nibras.app.common.exception.AppException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Cards are rebuilt per viewer at read time; an unavailable card leaks no author, caption or thumbnail. */
class ShareCardServiceTest {

    ShareableContentService content = mock(ShareableContentService.class);
    ShareCardService svc = new ShareCardService(content, new ObjectMapper());
    UUID id = UUID.randomUUID(), author = UUID.randomUUID(), viewer = UUID.randomUUID();

    private ShareableContent available(ShareContentType type, ShareMatrix.Visibility vis) {
        return new ShareableContent(type, id, null, true, true, vis, author, "aryan", "Aryan K", "https://cdn/avatar.jpg", "caption",
                "https://cdn/thumb.jpg", 720, 1280, 0.5625, null, null, true, true, false, true, vis == ShareMatrix.Visibility.PUBLIC, null);
    }

    private static String json(ShareContentType t, UUID id) { return "{\"t\":\"" + t + "\",\"id\":\"" + id + "\"}"; }

    @Test void anAvailableCardCarriesTheApprovedMetadataAndARoute() {
        when(content.resolve(ShareContentType.REEL, id, viewer)).thenReturn(available(ShareContentType.REEL, ShareMatrix.Visibility.PUBLIC));
        ShareCardResponse c = svc.cardFor(json(ShareContentType.REEL, id), viewer);
        assertThat(c.available()).isTrue();
        assertThat(c.route()).isEqualTo("/reels/" + id);
        assertThat(c.author().username()).isEqualTo("aryan");
        assertThat(c.thumbnailUrl()).isEqualTo("https://cdn/thumb.jpg");
        assertThat(c.aspectRatio()).isEqualTo(0.5625);
    }

    @Test void whenAccessIsLostTheCardBecomesUnavailableWithNothingElse() {
        when(content.resolve(ShareContentType.POST, id, viewer)).thenReturn(ShareableContent.unavailable(ShareContentType.POST, id, ShareMatrix.Unavailable.REMOVED));
        ShareCardResponse c = svc.cardFor(json(ShareContentType.POST, id), viewer);
        assertThat(c.available()).isFalse();
        assertThat(c.unavailableReason()).isEqualTo("REMOVED");
        assertThat(c.author()).isNull();
        assertThat(c.caption()).isNull();
        assertThat(c.thumbnailUrl()).isNull();
        assertThat(c.route()).isNull();
    }

    @Test void aModerationChangeAfterSendingTurnsTheCardUnavailable() {
        ShareableContent pending = new ShareableContent(ShareContentType.POST, id, null, true, false, ShareMatrix.Visibility.PUBLIC, author, "a", "A", null,
                "c", null, null, null, null, null, null, true, true, false, true, false, null);
        when(content.resolve(ShareContentType.POST, id, viewer)).thenReturn(pending);
        ShareCardResponse c = svc.cardFor(json(ShareContentType.POST, id), viewer);
        assertThat(c.available()).isFalse();
        assertThat(c.unavailableReason()).isEqualTo("NOT_APPROVED");
        assertThat(c.thumbnailUrl()).isNull();
    }

    @Test void anUnknownOrAnonymousViewerNeverGetsACard() {
        assertThat(svc.cardFor(json(ShareContentType.POST, id), null).available()).isFalse();
        assertThat(svc.cardFor(json(ShareContentType.POST, id), null).unavailableReason()).isEqualTo("NOT_VISIBLE");
    }

    @Test void garbageReferencesAreUnavailableNotErrors() {
        assertThat(svc.cardFor("not json", viewer).available()).isFalse();
        assertThat(svc.cardFor("{\"t\":\"WAT\",\"id\":\"" + id + "\"}", viewer).unavailableReason()).isEqualTo("NOT_FOUND");
        assertThat(svc.cardFor("{\"t\":\"POST\",\"id\":\"x\"}", viewer).available()).isFalse();
    }

    private ShareRefDto ref(String type, UUID cid) { ShareRefDto r = new ShareRefDto(); r.setContentType(type); r.setContentId(cid); return r; }

    @Test void sendingValidatesTheReferenceAndStoresOnlyAReference() {
        when(content.resolve(ShareContentType.POST, id, viewer)).thenReturn(available(ShareContentType.POST, ShareMatrix.Visibility.PUBLIC));
        assertThat(svc.validatedReferenceJson(viewer, ref("POST", id))).isEqualTo(json(ShareContentType.POST, id));
    }

    @Test void sendingRefusesMissingUnavailableAndUnsharableContent() {
        assertThatThrownBy(() -> svc.validatedReferenceJson(viewer, null)).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> svc.validatedReferenceJson(viewer, ref("TAG", id))).isInstanceOf(AppException.class);
        when(content.resolve(any(ShareContentType.class), any(UUID.class), any(UUID.class)))
                .thenReturn(ShareableContent.unavailable(ShareContentType.POST, id, ShareMatrix.Unavailable.NOT_FOUND));
        assertThatThrownBy(() -> svc.validatedReferenceJson(viewer, ref("POST", id)))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("SHARE_CONTENT_NOT_FOUND"));
        // visible to the sender but sharing switched off by the owner
        ShareableContent off = new ShareableContent(ShareContentType.POST, id, null, true, true, ShareMatrix.Visibility.PUBLIC, author, "a", "A", null, "c", null,
                null, null, null, null, null, false, true, false, true, false, null);
        when(content.resolve(any(ShareContentType.class), any(UUID.class), any(UUID.class))).thenReturn(off);
        assertThatThrownBy(() -> svc.validatedReferenceJson(viewer, ref("POST", id)))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("SHARE_NOT_ALLOWED"));
    }
}
