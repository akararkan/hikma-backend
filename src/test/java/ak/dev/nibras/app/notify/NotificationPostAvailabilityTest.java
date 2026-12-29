package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.post.cassandra.entity.NotificationEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.NotificationLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.realtime.NotificationRedisPublisher;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.NotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A notification about a post that was deleted or removed is resolved at read time: shown as unavailable, never with the post's words. */
class NotificationPostAvailabilityTest {

    CassandraNotificationService cassandra = mock(CassandraNotificationService.class);
    UserRepository users = mock(UserRepository.class);
    PostByIdRepository posts = mock(PostByIdRepository.class);
    NotificationInboxService svc;
    UUID me = UUID.randomUUID(), aryan = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        NotificationSeenStore seen = mock(NotificationSeenStore.class);
        NotificationActorTrail trail = mock(NotificationActorTrail.class);
        svc = new NotificationInboxService(cassandra, mock(NotificationLookupRepository.class), seen, trail,
                mock(NotificationService.class), users, mock(NotificationRedisPublisher.class));
        ReflectionTestUtils.setField(svc, "postRows", posts);
        when(users.findActiveByIdIn(anyCollection())).thenReturn(List.of(User.builder().id(aryan).username("aryan").fname("Aryan").lname("K").build()));
        when(trail.latest(any())).thenReturn(List.of());
        when(seen.seenAmong(any(), anyCollection())).thenReturn(Set.of());
        when(cassandra.unreadCountFor(me)).thenReturn(0L);
    }

    private NotificationEntity row(String type, String resourceType, UUID resource) {
        return NotificationEntity.builder().userId(me).createdAt(Instant.parse("2026-12-22T10:00:00Z")).notificationId(UUID.randomUUID())
                .type(type).title("Aryan commented").body("Aryan: the post text snippet here").actorId(aryan).lastActorId(aryan).aggregateCount(1L)
                .resourceType(resourceType).resourceId(resource).groupKey("g").read(false).build();
    }

    private PostByIdEntity post(UUID id, String status) {
        return PostByIdEntity.builder().id(id).authorId(me).status(status).build();
    }

    @Test
    void aDeletedPostsNotificationIsMarkedUnavailableWithNoSnippetAndNoThumbnail() {
        UUID gone = UUID.randomUUID(), live = UUID.randomUUID();
        NotificationEntity a = row("POST_REACTED", "Post", gone), b = row("POST_REACTED", "Post", live);
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(a, b));
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(gone, "DELETED"), post(live, "PUBLISHED")));
        var items = svc.list(me, null, 10, "ALL", "en").items();
        var first = items.get(0);
        assertThat(first.unavailable()).isTrue();
        assertThat(first.body()).isEqualTo(NotificationInboxService.UNAVAILABLE_TEXT);
        assertThat(first.text()).isEqualTo(NotificationInboxService.UNAVAILABLE_TEXT);
        assertThat(first.thumbnailUrl()).isNull();
        assertThat(first.id()).isEqualTo(a.getNotificationId());
        assertThat(first.actorUsername()).isEqualTo("aryan");
        assertThat(items.get(1).unavailable()).as("a live post is untouched").isNull();
        assertThat(items.get(1).body()).isEqualTo("Aryan: the post text snippet here");
    }

    @Test
    void aRemovedOrMissingPostIsUnavailableToo() {
        UUID removed = UUID.randomUUID(), missing = UUID.randomUUID();
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("POST_REACTED", "Post", removed), row("POST_REACTED", "Reel", missing)));
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(removed, "REMOVED")));
        assertThat(svc.list(me, null, 10, "ALL", "en").items()).allSatisfy(i -> assertThat(i.unavailable()).isTrue());
    }

    @Test
    void aRestoredPostsNotificationIsBackToNormalWithoutRewritingAnyRow() {
        UUID id = UUID.randomUUID();
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("POST_REACTED", "Post", id)));
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(id, "DELETED")));
        assertThat(svc.list(me, null, 10, "ALL", "en").items().get(0).unavailable()).isTrue();
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(id, "PUBLISHED")));
        var back = svc.list(me, null, 10, "ALL", "en").items().get(0);
        assertThat(back.unavailable()).isNull();
        assertThat(back.body()).contains("snippet");
    }

    @Test
    void aFailedLookupMarksNothing() {
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("POST_REACTED", "Post", UUID.randomUUID())));
        when(posts.findAllById(anyIterable())).thenThrow(new IllegalStateException("cassandra down"));
        assertThat(svc.list(me, null, 10, "ALL", "en").items().get(0).unavailable()).isNull();
    }

    @Test
    void notificationsAboutOtherThingsAreNeverLookedUp() {
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("NEW_FOLLOWER", "User", aryan)));
        svc.list(me, null, 10, "ALL", "en");
        verifyNoInteractions(posts);
    }

    @Test
    void theOldJsonShapeIsUnchangedWhileNothingIsUnavailable() throws Exception {
        UUID id = UUID.randomUUID();
        when(cassandra.inbox(eq(me), anyInt())).thenReturn(List.of(row("POST_REACTED", "Post", id)));
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(id, "PUBLISHED")));
        var item = svc.list(me, null, 10, "ALL", "en").items().get(0);
        var json = new ObjectMapper().findAndRegisterModules().setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL).valueToTree(item);
        assertThat(json.has("unavailable")).isFalse();
    }
}
