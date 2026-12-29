package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.extras.ChatDbSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** BF1 SQL of {@link ChatAttachmentStore} (claim, view-once, take-down) against the real local Postgres, rolled back. */
class ChatAttachmentStoreBf1IT extends ChatDbSupport {

    ChatAttachmentStore store;
    final UUID uploader = UUID.randomUUID(), conv = UUID.randomUUID();

    @BeforeEach
    void wire() { store = new ChatAttachmentStore(jdbc); }

    private UUID ready(AttachmentKind kind, String key) {
        UUID id = UUID.randomUUID();
        store.insertDeclared(id, uploader, conv, kind, "x.jpg", "image/jpeg", 100, null, false);
        assertTrue(store.markProcessing(id, key, null, 100, "image/jpeg", null, 10, 10, null));
        assertTrue(store.markReady(id, key, "image/jpeg", 100, null, null, null, false, "SKIPPED_IMAGE"));
        return id;
    }

    @Test
    void claimIsExclusiveUntilReleasedOrTheLeaseRunsOut() {
        UUID id = UUID.randomUUID();
        store.insertDeclared(id, uploader, conv, AttachmentKind.FILE, "a.pdf", "application/pdf", 10, null, true);
        store.markProcessing(id, "chat/a.pdf", null, 10, "application/pdf", null, null, null, null);
        assertTrue(store.claim(id, "w1", 300));
        assertTrue(store.claim(id, "w1", 300), "the holder may re-claim (redelivery to the same worker)");
        assertFalse(store.claim(id, "w2", 300), "another worker must not take a live claim");
        store.releaseClaim(id, "w1");
        assertTrue(store.claim(id, "w2", 300));
        jdbc.update("UPDATE chat_attachments SET claimed_at = now() - interval '10 minutes' WHERE id = :id", Map.of("id", id));
        assertTrue(store.claim(id, "w3", 300), "a stale claim (dead worker) is taken over");
    }

    @Test
    void claimRefusesRowsThatAreNoLongerProcessing() {
        UUID id = ready(AttachmentKind.IMAGE, "media/r.jpg");
        assertFalse(store.claim(id, "w1", 300));
    }

    @Test
    void viewOnceMarkingOpensAndCounts() {
        UUID id = ready(AttachmentKind.IMAGE, "media/v.jpg");
        Instant exp = Instant.now().plusSeconds(3600);
        assertEquals(1, store.markViewOnce(List.of(id), uploader, exp));
        assertEquals(0, store.markViewOnce(List.of(id), UUID.randomUUID(), exp), "only the uploader's own row");
        ChatAttachment a = store.find(id).orElseThrow();
        assertTrue(a.viewOnce());
        assertNotNull(a.viewOnceExpiresAt());

        UUID r1 = UUID.randomUUID(), r2 = UUID.randomUUID();
        assertTrue(store.recordViewOnceOpen(id, r1));
        assertFalse(store.recordViewOnceOpen(id, r1), "the primary key is the 'only once' rule");
        assertTrue(store.recordViewOnceOpen(id, r2));
        assertEquals(java.util.Set.of(id), store.openedBy(r1, List.of(id)));
        assertEquals(java.util.Set.of(), store.openedBy(UUID.randomUUID(), List.of(id)));
        assertEquals(2, store.openCounts(List.of(id)).get(id));
    }

    @Test
    void expiredViewOnceRowsAreFound() {
        UUID id = ready(AttachmentKind.VOICE, "chat/voice/x.m4a");
        store.markViewOnce(List.of(id), uploader, Instant.now().plusSeconds(60));
        assertTrue(store.findViewOnceExpired(Instant.now(), 10).stream().noneMatch(a -> a.id().equals(id)));
        assertTrue(store.findViewOnceExpired(Instant.now().plusSeconds(120), 1000).stream().anyMatch(a -> a.id().equals(id)));
    }

    @Test
    void moveKeyIsACompareAndSet() {
        UUID id = ready(AttachmentKind.IMAGE, "media/m.jpg");
        assertFalse(store.moveKey(id, "media/other.jpg", "chat-private/view-once/x.jpg"));
        assertTrue(store.moveKey(id, "media/m.jpg", "chat-private/view-once/x.jpg"));
        assertEquals("chat-private/view-once/x.jpg", store.find(id).orElseThrow().storageKey());
    }

    @Test
    void takeDownRecordsWhoAndWhyAndIsDueForPurgeNow() {
        UUID id = ready(AttachmentKind.FILE, "media/t.pdf");
        UUID admin = UUID.randomUUID();
        assertTrue(store.takeDown(id, admin, "policy"));
        assertFalse(store.takeDown(id, admin, "again"), "idempotent");
        ChatAttachment a = store.find(id).orElseThrow();
        assertEquals(AttachmentState.DELETED, a.state());
        Map<String, Object> row = jdbc.queryForMap("SELECT taken_down_by, taken_down_reason FROM chat_attachments WHERE id = :id", Map.of("id", id));
        assertEquals(admin, row.get("taken_down_by"));
        assertEquals("policy", row.get("taken_down_reason"));
        assertTrue(store.findDuePurge(Instant.now().plusSeconds(1), 1000).stream().anyMatch(x -> x.id().equals(id)));
    }
}
