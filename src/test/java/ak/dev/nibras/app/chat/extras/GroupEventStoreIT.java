package ak.dev.nibras.app.chat.extras;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** BF1 SQL of {@link GroupEventStore} against the real local Postgres, rolled back. */
class GroupEventStoreIT extends ChatDbSupport {

    GroupEventStore store;
    final UUID conv = UUID.randomUUID(), creator = UUID.randomUUID();

    @BeforeEach
    void wire() { store = new GroupEventStore(jdbc); }

    private UUID event(Instant starts, Instant due) {
        UUID id = UUID.randomUUID();
        store.insert(new GroupEventStore.EventRow(id, conv, null, creator, "EVENT", "Study circle", "Bring notes",
                starts, null, "{\"latitude\":36.19,\"longitude\":44.01}", 30, due, null, null, 0, null, null));
        return id;
    }

    @Test
    void insertFindAndPlaceRoundTrip() {
        Instant starts = Instant.now().plus(Duration.ofDays(1));
        UUID id = event(starts, starts.minus(Duration.ofMinutes(30)));
        store.setMessageId(id, 12345L);
        GroupEventStore.EventRow e = store.find(id).orElseThrow();
        assertEquals("Study circle", e.title());
        assertEquals(12345L, e.messageId());
        assertTrue(e.placeJson().contains("44.01"));
        assertEquals(0, e.version());
    }

    @Test
    void listShowsUpcomingAndOnlyIncludesThePastOnRequest() {
        UUID up = event(Instant.now().plus(Duration.ofHours(5)), null);
        UUID past = event(Instant.now().minus(Duration.ofDays(2)), null);
        List<UUID> upcoming = store.list(conv, false, 50).stream().map(GroupEventStore.EventRow::id).toList();
        assertTrue(upcoming.contains(up));
        assertFalse(upcoming.contains(past));
        assertTrue(store.list(conv, true, 50).stream().anyMatch(e -> e.id().equals(past)));
        assertEquals(1, store.countActive(conv));
        store.cancel(up);
        assertEquals(0, store.countActive(conv));
    }

    @Test
    void updateIsOptimisticAndResetsTheReminderWhenTheTimeMoves() {
        Instant starts = Instant.now().plus(Duration.ofDays(1));
        UUID id = event(starts, starts.minus(Duration.ofMinutes(30)));
        jdbc.update("UPDATE chat_group_events SET reminder_sent_at = now() WHERE id = :id", java.util.Map.of("id", id));
        Instant moved = starts.plus(Duration.ofHours(2));
        assertFalse(store.update(id, 7, "x", null, moved, null, null, 30, moved.minus(Duration.ofMinutes(30))), "stale version");
        assertTrue(store.update(id, 0, "Moved", null, moved, null, null, 30, moved.minus(Duration.ofMinutes(30))));
        GroupEventStore.EventRow e = store.find(id).orElseThrow();
        assertEquals(1, e.version());
        assertNull(e.reminderSentAt(), "a moved event must be reminded again");
        assertFalse(store.update(id, 0, "again", null, moved, null, null, 30, null), "the old version no longer matches");
    }

    @Test
    void rsvpUpsertsCountsAndClears() {
        UUID id = event(Instant.now().plus(Duration.ofDays(1)), null);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        store.rsvp(id, a, "GOING");
        store.rsvp(id, b, "MAYBE");
        store.rsvp(id, a, "NOT_GOING");                 // changed mind: one row per person
        assertEquals(1, store.counts(id).get("NOT_GOING"));
        assertEquals(1, store.counts(id).get("MAYBE"));
        assertNull(store.counts(id).get("GOING"));
        assertEquals("MAYBE", store.responseOf(id, b).orElseThrow());
        assertEquals(List.of(b), store.responders(id, List.of("GOING", "MAYBE")));
        store.clearRsvp(id, b);
        assertTrue(store.responseOf(id, b).isEmpty());
        assertEquals(1, store.all(id).size());
    }

    @Test
    void aDueReminderIsClaimedExactlyOnce() {
        UUID id = event(Instant.now().plus(Duration.ofMinutes(10)), Instant.now().minusSeconds(5));
        assertTrue(store.dueReminders(Instant.now(), 1000).stream().anyMatch(e -> e.id().equals(id)));
        assertTrue(store.claimReminder(id));
        assertFalse(store.claimReminder(id), "a second instance must not remind again");
        assertTrue(store.dueReminders(Instant.now(), 1000).stream().noneMatch(e -> e.id().equals(id)));
    }

    @Test
    void cancelledEventsAreNeverReminded() {
        UUID id = event(Instant.now().plus(Duration.ofMinutes(10)), Instant.now().minusSeconds(5));
        assertTrue(store.cancel(id));
        assertFalse(store.cancel(id));
        assertTrue(store.dueReminders(Instant.now(), 1000).stream().noneMatch(e -> e.id().equals(id)));
    }

    @Test
    void deletingTheConversationRemovesEventsAndAnswers() {
        UUID id = event(Instant.now().plus(Duration.ofDays(1)), null);
        store.rsvp(id, UUID.randomUUID(), "GOING");
        assertEquals(1, store.deleteForConversation(conv));
        assertTrue(store.find(id).isEmpty());
        assertTrue(store.all(id).isEmpty());
    }
}
