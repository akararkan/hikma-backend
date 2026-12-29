package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.reels.ReelCatalog.ReelMeta;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.TopicScoreStore;
import ak.dev.nibras.app.post.cassandra.service.AuthorAffinityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Intake bounds, server-side derivation, idempotency, and what is (and is not) learned. */
class ReelEventServiceTest {

    private final FeedProperties props = new FeedProperties();
    private ReelStore store;
    private ReelCatalog catalog;
    private ReelSessionStore sessions;
    private ReelTestPoolService pools;
    private TopicScoreStore topics;
    private FeedPreferenceStore prefs;
    private AuthorAffinityService affinity;
    private RabbitTemplate rabbit;
    private ReelEventService service;

    private final UUID user = UUID.randomUUID();
    private final UUID reel = UUID.randomUUID();
    private final UUID creator = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        store = mock(ReelStore.class);
        catalog = mock(ReelCatalog.class);
        sessions = mock(ReelSessionStore.class);
        pools = mock(ReelTestPoolService.class);
        topics = mock(TopicScoreStore.class);
        prefs = mock(FeedPreferenceStore.class);
        affinity = mock(AuthorAffinityService.class);
        rabbit = mock(RabbitTemplate.class);
        service = new ReelEventService(props, store, catalog, sessions, pools, topics, prefs, affinity, rabbit,
                new ObjectMapper().findAndRegisterModules(), mock(StringRedisTemplate.class), new SimpleMeterRegistry());
        when(catalog.load(any())).thenReturn(Map.of(reel, new ReelMeta(reel, creator, "PUBLISHED", "PUBLIC", 7, "t",
                Instant.now(), 30_000, true, null, null, "ckb", "15-30")));
        when(sessions.interest(any(), any())).thenReturn(new HashMap<>());
        when(store.accountCreatedAt(user)).thenReturn(Instant.now().minusSeconds(86400L * 90));
    }

    private ReelEvent event(String id, String type, UUID reelId, Integer watch, String interaction, String feedback) {
        return new ReelEvent(id, type, reelId, "s1", "rq1", Instant.now(), 0, null, null, null, null, null, null,
                watch, 30_000, "swipe", null, interaction, feedback, null);
    }

    @Test @DisplayName("a batch is capped at 50 events; the rest are ignored")
    void batchCap() {
        List<ReelEvent> many = new ArrayList<>();
        for (int i = 0; i < 70; i++) many.add(event("e" + i, "reel_impression", reel, null, null, null));
        EventsAck ack = service.accept(user, reel, many);
        assertThat(ack.accepted()).isEqualTo(50);
        assertThat(ack.ignored()).isEqualTo(20);
        verify(rabbit, times(50)).send(anyString(), startsWith("reels.view."), any(Message.class));
    }

    @Test @DisplayName("events for a different Reel, unknown types and id-less events are ignored")
    void validation() {
        List<ReelEvent> evs = List.of(
                event("a", "reel_view_end", reel, 5000, null, null),
                event("b", "reel_view_end", UUID.randomUUID(), 5000, null, null),     // another reel
                event("c", "reel_hack", reel, null, null, null),                      // unknown type
                event("", "reel_view_end", reel, 5000, null, null),                   // no id
                event("d", "reel_stall", reel, null, null, null));
        EventsAck ack = service.accept(user, reel, evs);
        assertThat(ack.accepted()).isEqualTo(2);
        assertThat(ack.ignored()).isEqualTo(3);
    }

    @Test @DisplayName("if the broker is down the event is processed inline, not lost")
    void brokerDownFallsBackInline() {
        doThrow(new RuntimeException("down")).when(rabbit).send(anyString(), anyString(), any(Message.class));
        when(store.insertView(any())).thenReturn(true);
        EventsAck ack = service.accept(user, reel, List.of(event("a", "reel_view_end", reel, 29_000, null, null)));
        assertThat(ack.accepted()).isEqualTo(1);
        verify(store).insertView(any());
    }

    @Test @DisplayName("the server derives qualified / fast-skip / completed — it never takes them from the client")
    void derivedFlags() {
        when(store.insertView(any())).thenReturn(true);
        service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 29_000, null, null), true, Instant.now(), 1));
        var cap = org.mockito.ArgumentCaptor.forClass(ReelStore.ViewRow.class);
        verify(store).insertView(cap.capture());
        assertThat(cap.getValue().completed()).isTrue();
        assertThat(cap.getValue().qualified()).isTrue();
        assertThat(cap.getValue().fastSkip()).isFalse();
        assertThat(cap.getValue().creatorId()).isEqualTo(creator);
    }

    @Test @DisplayName("#25-style idempotency: a replayed view_end changes nothing")
    void replayIsNoOp() {
        when(store.insertView(any())).thenReturn(false);                               // already stored
        boolean first = service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 29_000, null, null), true, Instant.now(), 1));
        assertThat(first).isFalse();
        verifyNoInteractions(topics, affinity);
        verify(store, never()).bump(any(), any());
        verify(sessions, never()).saveInterest(any(), any(), any());
    }

    @Test @DisplayName("#21 one fast skip does not change stored topic interest or affinity")
    void fastSkipLearnsNothingPersistent() {
        when(store.insertView(any())).thenReturn(true);
        service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 400, null, null), true, Instant.now(), 1));
        verify(topics, never()).bump(any(), any(), anyDouble(), anyDouble());
        verifyNoInteractions(affinity);
    }

    @Test @DisplayName("autoplay without attention (<1s) teaches nothing at all")
    void noAttentionNoLearning() {
        when(store.insertView(any())).thenReturn(true);
        when(store.quickExitsSince(any(), anyInt(), anyInt())).thenReturn(9);          // inside a scrolling burst: not even a skip
        service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 300, null, null), true, Instant.now(), 1));
        verify(sessions, never()).saveInterest(any(), any(), any());
        verify(topics, never()).bump(any(), any(), anyDouble(), anyDouble());
    }

    @Test @DisplayName("a completion teaches the feed: session vector, topic interest, creator affinity")
    void completionLearns() {
        when(store.insertView(any())).thenReturn(true);
        service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 29_500, null, null), true, Instant.now(), 1));
        verify(sessions).saveInterest(eq(user), eq("s1"), any());
        verify(topics).bump(eq(user), eq(7), anyDouble(), anyDouble());
        verify(affinity).record(eq(user), eq(creator), anyLong());
    }

    @Test @DisplayName("stalls are quality-of-experience only: no learning, no row")
    void stallsAreNotPreferences() {
        service.process(new QueuedEvent(user, event("a", "reel_stall", reel, null, null, null), true, Instant.now(), 1));
        verifyNoInteractions(topics, affinity);
        verify(store, never()).insertView(any());
    }

    @Test @DisplayName("hide writes explicit feedback (so eligibility excludes it everywhere) and lowers the topic")
    void hideWritesFeedback() {
        service.process(new QueuedEvent(user, event("a", "reel_feedback", reel, null, null, "hide"), true, Instant.now(), 1));
        var cap = org.mockito.ArgumentCaptor.forClass(FeedPreferenceStore.Feedback.class);
        verify(prefs).addFeedback(cap.capture());
        assertThat(cap.getValue().kind()).isEqualTo("HIDE");
        assertThat(cap.getValue().scope()).isEqualTo("POST");
        assertThat(cap.getValue().postId()).isEqualTo(reel);
        verify(topics).bump(eq(user), eq(7), doubleThat(d -> d < 0), doubleThat(d -> d < 0));
    }

    @Test @DisplayName("a report is recorded and the Reel's pool is re-evaluated at once (may hold it)")
    void reportTriggersEvaluation() {
        when(store.pool(reel)).thenReturn(Optional.of(new ReelStore.PoolRow(reel, creator, 1, "15-30", "ckb", 7, 100, 100,
                50, 0, 0, 0, 0, 0, 0, 0, 0, 0, Instant.now(), null, null, Instant.now())));
        service.process(new QueuedEvent(user, event("a", "reel_feedback", reel, null, null, "report"), true, Instant.now(), 1));
        verify(prefs).addFeedback(argThat(f -> "REPORT".equals(f.kind())));
        verify(pools).evaluateNow(reel);
    }

    @Test @DisplayName("untrusted (brand-new account) engagement is not counted toward a SCALE-stage Reel")
    void integrityDiscardsYoungAccountsAtScale() {
        when(store.insertView(any())).thenReturn(true);
        when(store.pool(reel)).thenReturn(Optional.of(new ReelStore.PoolRow(reel, creator, 3, "15-30", "ckb", 7, 9000, 8000,
                5000, 0, 0, 0, 0, 0, 0, 0, 0, 0, Instant.now(), null, null, Instant.now())));
        service.process(new QueuedEvent(user, event("a", "reel_view_end", reel, 29_500, null, null), false, Instant.now(), 1));
        verify(store, never()).bump(any(), any());
    }
}
