package ak.dev.nibras.app.guest.events;

import ak.dev.nibras.app.guest.project.GuestProjectionStore;
import ak.dev.nibras.app.guest.project.GuestProjector;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GuestPurgeConsumerTest {

    private final GuestProjectionStore store = mock(GuestProjectionStore.class);
    private final GuestProjector projector = mock(GuestProjector.class);
    @SuppressWarnings("unchecked")
    private final java.util.List<Collection<String>> purged = new java.util.ArrayList<>();
    private final CdnPurgeClient cdn = purged::add;
    private final RabbitGuestPurgePublisher publisher = mock(RabbitGuestPurgePublisher.class);
    private final GuestPurgeConsumer consumer = new GuestPurgeConsumer(store, projector, cdn, publisher, new ObjectMapper(), "guest.purge.test");

    @Test
    void postEventHidesFirstThenReprojectsThenPurgesItsKey() {
        UUID id = UUID.randomUUID();
        consumer.apply("post", id);
        InOrder o = inOrder(store, projector);
        o.verify(store).hidePost(id);
        o.verify(projector).project(id);
        assertThat(purged).hasSize(1);
        assertThat(purged.get(0)).containsExactly("post:" + id);
    }

    @Test
    void userEventForAHiddenAuthorHidesAllTheirPosts() {
        UUID id = UUID.randomUUID();
        when(store.authorIsGuestVisible(id)).thenReturn(false);
        consumer.apply("user", id);
        verify(store).hideAuthor(id);
        verify(projector, never()).project(any());
        assertThat(purged.get(0)).containsExactly("user:" + id);
    }

    @Test
    void userEventForAVisibleAuthorReprojectsTheirPosts() {
        UUID id = UUID.randomUUID(), p1 = UUID.randomUUID(), p2 = UUID.randomUUID();
        when(store.authorIsGuestVisible(id)).thenReturn(true);
        when(store.postsOfAuthor(eq(id), anyInt())).thenReturn(List.of(p1, p2));
        consumer.apply("user", id);
        verify(projector).project(p1);
        verify(projector).project(p2);
        verify(store, never()).hideAuthor(any());
    }

    @Test
    void assetEventHidesAndReprojectsEveryPostUsingTheFile() {
        UUID asset = UUID.randomUUID(), p = UUID.randomUUID();
        when(store.postsOfAsset(asset)).thenReturn(List.of(p));
        consumer.apply("asset", asset);
        verify(store).hidePost(p);
        verify(projector).project(p);
        assertThat(purged.get(0)).containsExactly("post:" + p);
    }

    @Test
    void unknownTypeDoesNothing() {
        consumer.apply("weird", UUID.randomUUID());
        verifyNoInteractions(store, projector);
        assertThat(purged).isEmpty();
    }

    @Test
    void helpersNeverThrowAndAcceptNull() {
        GuestVisibilityChangedPublisher broken = mock(GuestVisibilityChangedPublisher.class);
        doThrow(new IllegalStateException("x")).when(broken).postVisibilityChanged(any());
        doThrow(new IllegalStateException("x")).when(broken).guestVisibilityChanged(any());
        doThrow(new IllegalStateException("x")).when(broken).mediaAssetChanged(any());
        assertThatCode(() -> {
            GuestPurge.post(broken, UUID.randomUUID());
            GuestPurge.user(broken, UUID.randomUUID());
            GuestPurge.asset(broken, UUID.randomUUID());
            GuestPurge.post(null, UUID.randomUUID());
        }).doesNotThrowAnyException();
    }

    @Test
    void unreadableMessageIsDroppedNotRetriedForever() {
        org.springframework.amqp.core.Message m = new org.springframework.amqp.core.Message("not json".getBytes());
        assertThatCode(() -> consumer.onMessage(m)).doesNotThrowAnyException();
        verifyNoInteractions(store, projector);
    }

    @Test
    void aFailingPurgeGoesToTheRetryLadderThenTheDlq() throws Exception {
        UUID id = UUID.randomUUID();
        doThrow(new IllegalStateException("db")).when(store).hidePost(id);
        byte[] body = ("{\"type\":\"post\",\"id\":\"" + id + "\",\"attempt\":0}").getBytes();
        consumer.onMessage(new org.springframework.amqp.core.Message(body));
        verify(publisher).sendRaw(eq(GuestPurgeQueueConfig.retryKey("guest.purge.test", 1)), eq("post"), eq(id), eq(1));
        int last = GuestPurgeQueueConfig.RETRY_MS.length;
        byte[] lastBody = ("{\"type\":\"post\",\"id\":\"" + id + "\",\"attempt\":" + last + "}").getBytes();
        consumer.onMessage(new org.springframework.amqp.core.Message(lastBody));
        verify(publisher).sendRaw(eq("guest.purge.test.dead"), eq("post"), eq(id), eq(last));
    }
}
