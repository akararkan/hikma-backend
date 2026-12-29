package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.dto.response.MediaRefResponse;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: attachment state + view-once status on message media, with ONE lookup per page; legacy refs untouched. */
class ChatMediaStateResolverTest {

    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ViewOnceService viewOnce = mock(ViewOnceService.class);
    ChatMediaStateResolver resolver = new ChatMediaStateResolver(store, viewOnce);
    final UUID viewer = UUID.randomUUID(), conv = UUID.randomUUID();

    private static MediaRefResponse ref(UUID attachmentId, boolean viewOnce) {
        return new MediaRefResponse("IMAGE", viewOnce ? null : "media/k.jpg", viewOnce ? null : "/api/v1/media/media/k.jpg",
                null, null, "image/jpeg", 10L, 1, 1, null, null, "k.jpg", null, attachmentId, null, viewOnce ? Boolean.TRUE : null, null);
    }

    private MessageResponse msg(long id, MediaRefResponse... media) {
        return new MessageResponse(id, conv, UUID.randomUUID(), "u", "U", "IMAGE", null, List.of(media), null, null, null,
                null, List.of(), null, false, null, Instant.now(), false, null, null, null, null);
    }

    private static ChatAttachment row(UUID id, AttachmentState state, boolean viewOnce) {
        return new ChatAttachment(id, UUID.randomUUID(), UUID.randomUUID(), 1L, AttachmentKind.IMAGE, state, "k.jpg", "image/jpeg",
                10L, 10L, null, "media/k.jpg", null, null, null, null, null, false, 1, 1, null, null, null, 0, false,
                null, null, null, null, viewOnce, null);
    }

    @Test
    void fillsStateAndDropsAddressesOfDeletedFiles() {
        UUID ok = UUID.randomUUID(), gone = UUID.randomUUID();
        when(store.findAll(any())).thenReturn(List.of(row(ok, AttachmentState.READY, false), row(gone, AttachmentState.DELETED, false)));
        when(viewOnce.statusFor(eq(viewer), any())).thenReturn(Map.of());
        List<MessageResponse> out = resolver.enrich(List.of(msg(1, ref(ok, false)), msg(2, ref(gone, false))), viewer);
        MediaRefResponse a = out.get(0).media().get(0), b = out.get(1).media().get(0);
        assertEquals("READY", a.state());
        assertEquals("media/k.jpg", a.storageKey());
        assertEquals("DELETED", b.state());
        assertNull(b.url());
        assertNull(b.storageKey());
        assertEquals(gone, b.attachmentId());
        verify(store, times(1)).findAll(any());                              // one lookup for the page
    }

    @Test
    void viewOnceStatusComesFromTheService() {
        UUID v = UUID.randomUUID();
        when(store.findAll(any())).thenReturn(List.of(row(v, AttachmentState.READY, true)));
        when(viewOnce.statusFor(eq(viewer), any())).thenReturn(Map.of(v, "AVAILABLE"));
        MediaRefResponse r = resolver.enrich(List.of(msg(1, ref(v, true))), viewer).get(0).media().get(0);
        assertEquals("AVAILABLE", r.viewOnceStatus());
        assertEquals(Boolean.TRUE, r.viewOnce());
        assertNull(r.url());
    }

    @Test
    void legacyReferencesAndFailuresLeaveThePageAsIs() {
        MessageResponse legacy = msg(1, ref(null, false));
        List<MessageResponse> page = List.of(legacy);
        assertSame(page, resolver.enrich(page, viewer));
        verifyNoInteractions(store);

        UUID x = UUID.randomUUID();
        when(store.findAll(any())).thenThrow(new RuntimeException("db down"));
        List<MessageResponse> p2 = List.of(msg(2, ref(x, false)));
        assertSame(p2, resolver.enrich(p2, viewer), "a failed lookup must never break the read path");
    }
}
