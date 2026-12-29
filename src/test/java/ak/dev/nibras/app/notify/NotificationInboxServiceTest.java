package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.NotificationEntity;
import ak.dev.nibras.app.post.cassandra.entity.NotificationLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.NotificationLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.realtime.NotificationRedisPublisher;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NotificationInboxServiceTest {

    CassandraNotificationService cassandra = mock(CassandraNotificationService.class);
    NotificationLookupRepository lookups = mock(NotificationLookupRepository.class);
    NotificationSeenStore seenStore = mock(NotificationSeenStore.class);
    NotificationActorTrail trail = mock(NotificationActorTrail.class);
    NotificationService legacy = mock(NotificationService.class);
    UserRepository users = mock(UserRepository.class);
    NotificationRedisPublisher publisher = mock(NotificationRedisPublisher.class);
    NotificationInboxService svc;

    UUID me = UUID.randomUUID(), aryan = UUID.randomUUID(), dilan = UUID.randomUUID(), post = UUID.randomUUID();
    Instant t0 = Instant.parse("2026-12-22T10:00:00Z");

    @BeforeEach void setUp() {
        svc = new NotificationInboxService(cassandra, lookups, seenStore, trail, legacy, users, publisher);
        when(users.findActiveByIdIn(anyCollection())).thenReturn(List.of(
                User.builder().id(aryan).username("aryan").fname("Aryan").lname("K").build(),
                User.builder().id(dilan).username("dilan").fname("Dilan").lname("M").build()));
        when(trail.latest(any())).thenReturn(List.of());
        when(seenStore.seenAmong(any(), anyCollection())).thenReturn(Set.of());
        when(cassandra.unreadCountFor(me)).thenReturn(0L);
    }

    private NotificationEntity row(String type, int minutesAgo, boolean read, UUID actor, long count) {
        return NotificationEntity.builder().userId(me).createdAt(t0.minusSeconds(60L * minutesAgo)).notificationId(UUID.randomUUID())
                .type(type).title("t").body("b").actorId(actor).lastActorId(actor).aggregateCount(count)
                .resourceType("Post").resourceId(post).groupKey("g").read(read).build();
    }

    @Test void filterTabsOnlyReturnTheirTypesAndPageWithACursor() {
        List<NotificationEntity> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) all.add(row(i % 2 == 0 ? "NEW_FOLLOWER" : "POST_REACTED", i, false, aryan, 1));
        when(cassandra.inbox(eq(me), anyInt())).thenAnswer(i -> all);
        var page = svc.list(me, null, 2, "FOLLOWERS", "en");
        assertThat(page.items()).hasSize(2).allSatisfy(it -> assertThat(it.typeKey()).isEqualTo("social.follow"));
        assertThat(page.nextCursor()).isNotNull();
        // the cursor is the createdAt of the last returned row, so the next call starts strictly after it
        assertThat(NotificationInboxService.decodeCursor(page.nextCursor())).isEqualTo(page.items().get(1).createdAt().toInstant(java.time.ZoneOffset.UTC));
    }

    @Test void theLastPageHasNoCursor() {
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("POST_REACTED", 0, false, aryan, 1)));
        var page = svc.list(me, null, 10, "ALL", "en");
        assertThat(page.items()).hasSize(1);
        assertThat(page.nextCursor()).isNull();
    }

    @Test void aNextPageUsesTheCursorInstant() {
        Instant cursorAt = t0.minusSeconds(600);
        when(cassandra.inboxAfter(eq(me), eq(cursorAt), anyInt())).thenReturn(List.of(row("POST_REACTED", 11, false, aryan, 1)));
        var page = svc.list(me, NotificationInboxService.encodeCursor(cursorAt, UUID.randomUUID()), 5, "ALL", "en");
        assertThat(page.items()).hasSize(1);
        verify(cassandra).inboxAfter(eq(me), eq(cursorAt), anyInt());           // (the badge counts read the newest page separately)
    }

    @Test void badCursorAndBadFilterAreRejectedWithStableCodes() {
        assertThatThrownBy(() -> svc.list(me, "###", 5, "ALL", "en")).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("NOTIFICATION_BAD_CURSOR"));
        assertThatThrownBy(() -> svc.list(me, null, 5, "EVERYTHING", "en")).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("NOTIFICATION_BAD_FILTER"));
        assertThatThrownBy(() -> svc.list(me, null, 5, "NONE", "en")).isInstanceOf(AppException.class);
    }

    @Test void anAggregatedRowCarriesTextActorsAndStateInTheCallersLanguage() {
        NotificationEntity r = row("POST_REACTED", 1, false, dilan, 7);
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(r));
        when(trail.latest(r.getNotificationId())).thenReturn(List.of(dilan, aryan));
        var en = svc.list(me, null, 5, "ALL", "en").items().get(0);
        assertThat(en.actorCount()).isEqualTo(7);
        assertThat(en.actors()).extracting(NotificationInboxService.ActorView::username).containsExactly("dilan", "aryan");
        assertThat(en.text().replace("⁨", "").replace("⁩", "")).isEqualTo("Dilan M, Aryan K and 5 others liked your post");
        assertThat(en.priority()).isEqualTo("P2");
        assertThat(en.route()).isEqualTo("/posts/" + post);
        assertThat(en.targetType()).isEqualTo("POST");
        assertThat(en.seen()).isFalse();
        var ar = svc.list(me, null, 5, "ALL", "ar").items().get(0);
        assertThat(ar.text()).contains("أعجبوا").contains("5 أشخاص آخرين");
        // legacy fields are all still there
        assertThat(en.id()).isEqualTo(r.getNotificationId());
        assertThat(en.aggregateCount()).isEqualTo(7);
        assertThat(en.isRead()).isFalse();
        assertThat(en.deepLink()).isEqualTo("/posts/" + post);
    }

    @Test void seenAndReadAreDifferentStates() {
        NotificationEntity unseen = row("NEW_FOLLOWER", 1, false, aryan, 1);
        NotificationEntity seen = row("NEW_FOLLOWER", 2, false, aryan, 1);
        NotificationEntity read = row("NEW_FOLLOWER", 3, true, aryan, 1);
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(unseen, seen, read));
        when(seenStore.seenAmong(eq(me), anyCollection())).thenReturn(Set.of(seen.getNotificationId()));
        var items = svc.list(me, null, 10, "ALL", "en").items();
        assertThat(items.get(0).seen()).isFalse();
        assertThat(items.get(1).seen()).isTrue();        // shown, still unread
        assertThat(items.get(1).isRead()).isFalse();
        assertThat(items.get(2).seen()).as("read implies seen").isTrue();
    }

    @Test void unseenCountsOnlyUnreadRowsThatWereNeverShown() {
        NotificationEntity a = row("NEW_FOLLOWER", 1, false, aryan, 1), b = row("NEW_FOLLOWER", 2, false, aryan, 1), c = row("NEW_FOLLOWER", 3, true, aryan, 1);
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(a, b, c));
        when(cassandra.unreadCountFor(me)).thenReturn(2L);
        when(seenStore.seenAmong(eq(me), anyCollection())).thenReturn(Set.of(b.getNotificationId()));
        var counts = svc.counts(me);
        assertThat(counts.unread()).isEqualTo(2);
        assertThat(counts.unseen()).isEqualTo(1);
    }

    @Test void markSeenIgnoresIdsThatBelongToSomeoneElseAndNeverTouchesThem() {
        UUID mine = UUID.randomUUID(), foreign = UUID.randomUUID();
        when(lookups.findAllById(anyCollection())).thenReturn(List.of(
                NotificationLookupEntity.builder().notificationId(mine).userId(me).build(),
                NotificationLookupEntity.builder().notificationId(foreign).userId(UUID.randomUUID()).build()));
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of());
        svc.markSeen(me, List.of(mine, foreign, mine));
        ArgumentCaptor<Collection<UUID>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(seenStore).markSeen(eq(me), ids.capture());
        assertThat(ids.getValue()).containsExactly(mine);
    }

    @Test void markingSeenAndReadIsIdempotentAndEmptyInputIsANoOp() {
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of());
        assertThat(svc.markSeen(me, null)).containsEntry("updated", 0);
        assertThat(svc.markRead(me, List.of())).containsEntry("updated", 0);
        verify(legacy, never()).markManyRead(any());
    }

    @Test void openedMarksReadAndTellsOtherDevicesToDismiss() {
        UUID id = UUID.randomUUID();
        when(lookups.findAllById(anyCollection())).thenReturn(List.of(NotificationLookupEntity.builder().notificationId(id).userId(me).build()));
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of());
        svc.opened(me, id, "PUSH");
        verify(legacy).markOneRead(id);
        verify(seenStore).markSeen(eq(me), anyCollection());
        verify(publisher).publish(eq(me), eq(NotificationRedisPublisher.SseEventName.DISMISS), any());
    }

    @Test void openingSomeoneElsesNotificationDoesNothing() {
        UUID id = UUID.randomUUID();
        when(lookups.findAllById(anyCollection())).thenReturn(List.of(NotificationLookupEntity.builder().notificationId(id).userId(UUID.randomUUID()).build()));
        svc.opened(me, id, "INBOX");
        verify(legacy, never()).markOneRead(any());
        verify(publisher, never()).publish(any(), any(), any());
    }

    @Test void actionableRowsOfferFollowBackAndAcceptDecline() {
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("NEW_FOLLOWER", 1, false, aryan, 1), row("FOLLOW_REQUEST", 2, false, dilan, 1), row("POST_REACTED", 3, false, aryan, 1)));
        var items = svc.list(me, null, 10, "ALL", "en").items();
        assertThat(items.get(0).actionable().kind()).isEqualTo("FOLLOW_BACK");
        assertThat(items.get(1).actionable().kind()).isEqualTo("ACCEPT_DECLINE");
        assertThat(items.get(1).actionable().targetUserId()).isEqualTo(dilan);
        assertThat(items.get(2).actionable()).isNull();
    }
}
