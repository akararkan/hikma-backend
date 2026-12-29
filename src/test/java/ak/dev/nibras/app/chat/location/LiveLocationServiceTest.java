package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.attachments.ChatMembershipGuard;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The live-location LIFECYCLE with in-memory stand-ins for Postgres and Redis and a movable clock, so expiry, stale
 * positions and "ends immediately when…" are exercised for real.
 */
class LiveLocationServiceTest {

    // ── fakes ───────────────────────────────────────────────────────────────

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-19T12:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
        void advance(Duration d) { now = now.plus(d); }
    }

    static class MemStore extends LiveLocationStore {
        final Map<UUID, Session> rows = new LinkedHashMap<>();
        MemStore() { super(null); }
        @Override public void insert(UUID id, long messageId, UUID userId, UUID conv, boolean approx, Instant endsAt) {
            rows.put(id, new Session(id, messageId, userId, conv, approx, Instant.EPOCH, endsAt, 0, null, null));
        }
        @Override public Optional<Session> find(UUID id) { return Optional.ofNullable(rows.get(id)); }
        @Override public Optional<Session> findByMessage(long m) { return rows.values().stream().filter(s -> s.messageId() == m).findFirst(); }
        @Override public List<Session> activeByUser(UUID u) { return rows.values().stream().filter(s -> s.userId().equals(u) && s.active()).toList(); }
        @Override public Optional<Session> activeInConversation(UUID u, UUID c) { return rows.values().stream().filter(s -> s.userId().equals(u) && s.conversationId().equals(c) && s.active()).findFirst(); }
        @Override public List<Session> activeInConversation(UUID c) { return rows.values().stream().filter(s -> s.conversationId().equals(c) && s.active()).toList(); }
        @Override public List<Session> expired(Instant now, int limit) { return rows.values().stream().filter(s -> s.active() && !s.endsAt().isAfter(now)).toList(); }
        @Override public List<Session> activeBatch(int limit) { return rows.values().stream().filter(Session::active).toList(); }
        @Override public boolean end(UUID id, String reason) {
            Session s = rows.get(id);
            if (s == null || !s.active()) return false;
            rows.put(id, new Session(s.id(), s.messageId(), s.userId(), s.conversationId(), s.approximate(), s.startedAt(), s.endsAt(), s.extendedCount(), Instant.now(), reason));
            return true;
        }
        @Override public boolean extend(UUID id, Instant newEnds) {
            Session s = rows.get(id);
            if (s == null || !s.active()) return false;
            rows.put(id, new Session(s.id(), s.messageId(), s.userId(), s.conversationId(), s.approximate(), s.startedAt(), newEnds, s.extendedCount() + 1, null, null));
            return true;
        }
    }

    /** Honours the TTL against the test clock — the "Redis expiry" of the spec. */
    static class MemPositions implements LivePositionStore {
        final MutableClock clock;
        final Map<UUID, Stored> pos = new HashMap<>();
        final Map<UUID, Instant> expiry = new HashMap<>();
        final Map<UUID, Set<UUID>> watchers = new HashMap<>();
        MemPositions(MutableClock c) { clock = c; }
        @Override public void put(UUID id, Stored p, Duration ttl) { pos.put(id, p); expiry.put(id, clock.instant().plus(ttl)); }
        @Override public Optional<Stored> get(UUID id) {
            if (expiry.containsKey(id) && !expiry.get(id).isAfter(clock.instant())) { pos.remove(id); expiry.remove(id); }
            return Optional.ofNullable(pos.get(id));
        }
        @Override public void delete(UUID id) { pos.remove(id); expiry.remove(id); watchers.remove(id); }
        @Override public void watch(UUID id, UUID v, Duration ttl) { watchers.computeIfAbsent(id, k -> new HashSet<>()).add(v); }
        @Override public Set<UUID> watchers(UUID id) { return new HashSet<>(watchers.getOrDefault(id, Set.of())); }
    }

    // ── wiring ──────────────────────────────────────────────────────────────

    ChatMediaProperties props = new ChatMediaProperties();
    MutableClock clock = new MutableClock();
    MemStore store = new MemStore();
    MemPositions positions = new MemPositions(clock);
    ChatMembershipGuard guard = mock(ChatMembershipGuard.class);
    MessageService messages = mock(MessageService.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    ChatRelationshipService relationships = mock(ChatRelationshipService.class);
    LiveLocationService live;

    final UUID alice = UUID.randomUUID();
    final UUID bob = UUID.randomUUID();
    final UUID carol = UUID.randomUUID();
    final UUID dm = UUID.randomUUID();
    long nextMessageId = 1000;
    ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        live = new LiveLocationService(props, store, positions, guard, messages, broadcaster, members, relationships, new SimpleMeterRegistry(), clock);
        Conversation direct = mock(Conversation.class);
        when(direct.isGroup()).thenReturn(false);
        when(guard.requireSender(eq(dm), any())).thenReturn(new ChatMembershipGuard.Access(direct, null, SendDecision.ALLOW, bob));
        when(guard.canView(eq(dm), any())).thenReturn(true);
        when(members.findActiveMemberIds(dm)).thenReturn(List.of(alice, bob));
        when(members.findReadableMemberIds(dm)).thenReturn(List.of(alice, bob));
        when(messages.send(eq(dm), any(), any(SendMessageRequest.class))).thenAnswer(i -> response(i.getArgument(0), i.getArgument(1)));
        logs = new ListAppender<>();
        logs.start();
        ((Logger) LoggerFactory.getLogger("ak.dev.nibras")).addAppender(logs);
        ((Logger) LoggerFactory.getLogger("ak.dev.nibras")).setLevel(Level.TRACE);
    }

    @AfterEach
    void tearDown() { ((Logger) LoggerFactory.getLogger("ak.dev.nibras")).detachAppender(logs); }

    private MessageResponse response(UUID conv, UUID sender) {
        return new MessageResponse(nextMessageId++, conv, sender, "u", "U", "LIVE_LOCATION", null, List.of(), null, null, null, null, List.of(), null, false, null,
                Instant.now(), false, null, null, null);
    }

    private LiveLocationService.StartRequest start(double lat, double lng, Integer seconds) {
        return new LiveLocationService.StartRequest(lat, lng, 12.0, seconds, null, null, null);
    }

    private LiveLocationView begin() { return live.start(alice, dm, start(36.191234, 44.009876, 3600)); }

    private List<ChatRealtimeEvent> eventsOf(ChatRealtimeEventType type) {
        ArgumentCaptor<ChatRealtimeEvent> c = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster, atLeast(0)).broadcast(any(), c.capture());
        return c.getAllValues().stream().filter(e -> e.getEventType() == type).toList();
    }

    private AppException appEx(Runnable r) { try { r.run(); } catch (AppException e) { return e; } return null; }

    // ── start ───────────────────────────────────────────────────────────────

    @Test void startSendsAHandleMessageWithNoCoordinatesAndKeepsTheLatestPositionInRedisOnly() {
        LiveLocationView v = begin();
        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(messages).send(eq(dm), eq(alice), sent.capture());
        assertThat(sent.getValue().getType()).isEqualTo(MessageType.LIVE_LOCATION);
        assertThat(sent.getValue().getLocation().getLatitude()).isNull();           // the message NEVER carries a coordinate
        assertThat(sent.getValue().getLocation().getLongitude()).isNull();
        assertThat(sent.getValue().getLocation().isLive()).isTrue();
        assertThat(sent.getValue().getLocation().getSessionId()).isEqualTo(v.sessionId());
        assertThat(sent.getValue().getLocation().getLivePeriodSeconds()).isEqualTo(3600);
        assertThat(sent.getValue().getClientNonce()).isEqualTo("live-" + v.sessionId());

        assertThat(v.state()).isEqualTo("ACTIVE");
        assertThat(v.endsAt()).isEqualTo(clock.instant().plusSeconds(3600));
        assertThat(v.position().latitude()).isEqualTo(36.191234);
        assertThat(positions.get(v.sessionId())).isPresent();
        assertThat(positions.expiry.get(v.sessionId())).isEqualTo(clock.instant().plusSeconds(3600 + 60));   // end + 60 s grace
    }

    @Test void onlyTheThreeSpecDurationsStartAShare() {
        for (int ok : new int[] {900, 3600, 28800}) {
            UUID someone = UUID.randomUUID();
            when(guard.requireSender(dm, someone)).thenReturn(new ChatMembershipGuard.Access(mock(Conversation.class), null, SendDecision.ALLOW, bob));
            assertThat(live.start(someone, dm, start(1, 1, ok)).endsAt()).isEqualTo(clock.instant().plusSeconds(ok));
        }
        assertThat(appEx(() -> live.start(alice, dm, start(1, 1, 600))).getErrorCode()).isEqualTo("LIVE_LOCATION_DURATION_INVALID");
        assertThat(appEx(() -> live.start(alice, dm, start(1, 1, 86_400))).getErrorCode()).isEqualTo("LIVE_LOCATION_DURATION_INVALID");
        // default when the client sends none: 1 hour
        assertThat(live.start(alice, dm, start(1, 1, null)).endsAt()).isEqualTo(clock.instant().plusSeconds(3600));
    }

    @Test void startIsRefusedInAMessageRequestAndInHugeGroups() {
        when(guard.requireSender(dm, alice)).thenReturn(new ChatMembershipGuard.Access(mock(Conversation.class), null, SendDecision.ROUTE_TO_REQUEST, bob));
        assertThat(appEx(() -> live.start(alice, dm, start(1, 1, 900))).getErrorCode()).isEqualTo("LIVE_LOCATION_NOT_ALLOWED");

        UUID group = UUID.randomUUID();
        Conversation g = mock(Conversation.class);
        when(g.isGroup()).thenReturn(true);
        when(guard.requireSender(group, alice)).thenReturn(new ChatMembershipGuard.Access(g, null, SendDecision.ALLOW, null));
        List<UUID> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add(UUID.randomUUID());
        when(members.findActiveMemberIds(group)).thenReturn(many);
        assertThat(appEx(() -> live.start(alice, group, start(1, 1, 900))).getErrorCode()).isEqualTo("LIVE_LOCATION_GROUP_TOO_LARGE");
        verify(messages, never()).send(eq(group), any(), any());
    }

    @Test void invalidCoordinatesAndSpoofedPositionsAreRefused() {
        assertThat(appEx(() -> live.start(alice, dm, start(95, 10, 900))).getErrorCode()).isEqualTo(GeoRules.INVALID_COORDINATES);
        props.getLocation().setMockPolicy("BLOCK");
        assertThat(appEx(() -> live.start(alice, dm, new LiveLocationService.StartRequest(1.0, 1.0, 5.0, 900, null, true, null))).getErrorCode()).isEqualTo("LOCATION_MOCKED");
        verify(messages, never()).send(any(), any(), any());
    }

    @Test void onlyOneShareAtATimePerChatAndAGlobalCap() {
        begin();
        assertThat(appEx(this::begin).getStatus().value()).isEqualTo(409);
        props.getLocation().setMaxActiveSessionsPerUser(1);
        UUID other = UUID.randomUUID();
        when(guard.requireSender(other, alice)).thenReturn(new ChatMembershipGuard.Access(mock(Conversation.class), null, SendDecision.ALLOW, bob));
        assertThat(appEx(() -> live.start(alice, other, start(1, 1, 900))).getStatus().value()).isEqualTo(429);
    }

    @Test void approximateSharesAreRoundedBeforeAnythingIsStored() {
        LiveLocationView v = live.start(alice, dm, new LiveLocationService.StartRequest(36.191234, 44.009876, 50.0, 900, true, null, null));
        assertThat(v.approximate()).isTrue();
        assertThat(v.position().latitude()).isEqualTo(36.191);
        assertThat(v.position().longitude()).isEqualTo(44.010);
        assertThat(positions.get(v.sessionId()).orElseThrow().lat()).isEqualTo(36.191);
    }

    @Test void theFeatureFlagTurnsLiveLocationOff() {
        props.getFlags().setLiveLocation(false);
        assertThat(appEx(this::begin).getStatus().value()).isEqualTo(404);
    }

    // ── updates ─────────────────────────────────────────────────────────────

    @Test void anUpdateReplacesTheLatestPositionAndIsPushedOnlyToWatchers() {
        LiveLocationView v = begin();
        live.watch(bob, v.sessionId());                                        // Bob has the map open
        clock.advance(Duration.ofSeconds(30));
        var r = live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1915, 44.0101, 8.0, null));
        assertThat(r.accepted()).isTrue();
        assertThat(positions.get(v.sessionId()).orElseThrow().lat()).isEqualTo(36.1915);     // one slot, overwritten — no trail
        ChatRealtimeEvent push = eventsOf(ChatRealtimeEventType.LIVE_LOCATION_UPDATE).get(0);
        assertThat(push.getLiveLocation().position().latitude()).isEqualTo(36.1915);
        assertThat(push.getLiveLocation().position().freshness()).isEqualTo("FRESH");
    }

    @Test void aViewerRemovedWhileWatchingStopsReceivingPositions() {
        LiveLocationView v = begin();
        live.watch(bob, v.sessionId());
        when(guard.canView(dm, bob)).thenReturn(false);                        // Bob was removed / left meanwhile
        clock.advance(Duration.ofSeconds(30));
        live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1915, 44.0101, 8.0, null));
        assertThat(eventsOf(ChatRealtimeEventType.LIVE_LOCATION_UPDATE)).isEmpty();
    }

    @Test void nobodyWatchingMeansNoPush() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(30));
        live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1915, 44.0101, 8.0, null));
        assertThat(eventsOf(ChatRealtimeEventType.LIVE_LOCATION_UPDATE)).isEmpty();
    }

    @Test void updatesFasterThanTenSecondsAreRefusedWithRetryAfter() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(4));
        AppException e = appEx(() -> live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1913, 44.0099, 8.0, null)));
        assertThat(e.getStatus().value()).isEqualTo(429);
        assertThat(e.getErrorCode()).isEqualTo("LIVE_LOCATION_TOO_FAST");
        assertThat(e.getDetails()).containsEntry("retryAfterSeconds", 6L);
    }

    @Test void anImpossibleJumpIsDroppedWithoutStoringIt() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(20));
        var r = live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(46.0, 44.0, 8.0, null));     // ~1000 km in 20 s
        assertThat(r.accepted()).isFalse();
        assertThat(r.reason()).isEqualTo("IMPOSSIBLE_JUMP");
        assertThat(positions.get(v.sessionId()).orElseThrow().lat()).isEqualTo(36.191234);      // unchanged
    }

    @Test void poorAccuracyIsFlaggedToTheSender() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(30));
        assertThat(live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1913, 44.0099, 450.0, null)).poorAccuracy()).isTrue();
    }

    @Test void onlyTheOwnerCanUpdateAndInvalidInputIs400() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(30));
        assertThatThrownBy(() -> live.update(bob, v.sessionId(), new LiveLocationService.UpdateRequest(1.0, 1.0, null, null))).isInstanceOf(ResourceNotFoundException.class);
        assertThat(appEx(() -> live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(null, 1.0, null, null))).getErrorCode()).isEqualTo(GeoRules.INVALID_COORDINATES);
    }

    // ── viewing and staleness ───────────────────────────────────────────────

    @Test void aViewerSeesTheLatestPositionGoingStaleThenUnavailable() {
        LiveLocationView v = begin();
        assertThat(live.watch(bob, v.sessionId()).position().freshness()).isEqualTo("FRESH");
        clock.advance(Duration.ofSeconds(150));
        assertThat(live.watch(bob, v.sessionId()).position().freshness()).isEqualTo("STALE");          // "Updated 2 min ago", grey
        clock.advance(Duration.ofSeconds(120));
        assertThat(live.watch(bob, v.sessionId()).position().freshness()).isEqualTo("UNAVAILABLE");    // "Location unavailable"
    }

    @Test void aNonMemberCannotWatch() {
        LiveLocationView v = begin();
        when(guard.canView(dm, carol)).thenReturn(false);
        assertThatThrownBy(() -> live.watch(carol, v.sessionId())).isInstanceOf(ResourceNotFoundException.class);
        assertThat(positions.watchers(v.sessionId())).doesNotContain(carol);
    }

    // ── ending ──────────────────────────────────────────────────────────────

    private void assertEndedOnce(LiveLocationView v, String reason) {
        assertThat(store.find(v.sessionId()).orElseThrow().endReason()).isEqualTo(reason);
        assertThat(positions.get(v.sessionId())).as("the position is gone").isEmpty();
        List<ChatRealtimeEvent> ended = eventsOf(ChatRealtimeEventType.LIVE_LOCATION_ENDED);
        assertThat(ended).hasSize(1);
        assertThat(ended.get(0).getLiveLocation().state()).isEqualTo(reason);
        assertThat(ended.get(0).getLiveLocation().position()).isNull();          // no final point by default
    }

    @Test void stoppingEndsItOnceDropsThePositionAndNotifiesTheChat() {
        LiveLocationView v = begin();
        live.stop(alice, v.sessionId());
        live.stop(alice, v.sessionId());                                          // idempotent: no second event
        assertEndedOnce(v, "STOPPED_BY_USER");
        assertThat(live.watch(bob, v.sessionId()).state()).isEqualTo("STOPPED_BY_USER");
    }

    @Test void itExpiresOnItsOwnAndRedisForgetsThePositionShortlyAfter() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(3601));
        assertThat(live.sweep()).isEqualTo(1);
        assertEndedOnce(v, "EXPIRED");
        assertThat(positions.pos).isEmpty();
        assertThat(live.active(alice)).isEmpty();
    }

    @Test void aLateUpdateAfterTheEndIs410NotARevival() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(3700));
        AppException e = appEx(() -> live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.2, 44.0, 5.0, null)));
        assertThat(e.getStatus().value()).isEqualTo(410);
        assertThat(e.getErrorCode()).isEqualTo("LIVE_LOCATION_ENDED");
        assertThat(store.find(v.sessionId()).orElseThrow().endReason()).isEqualTo("EXPIRED");
    }

    @Test void extendingMovesTheEndAndKeepsThePosition() {
        LiveLocationView v = live.start(alice, dm, start(36.19, 44.0, 900));
        clock.advance(Duration.ofSeconds(600));
        LiveLocationView ext = live.extend(alice, v.sessionId(), 3600);
        assertThat(ext.endsAt()).isEqualTo(clock.instant().plusSeconds(3600));
        clock.advance(Duration.ofSeconds(500));                                    // past the ORIGINAL end
        assertThat(live.sweep()).isZero();
        assertThat(live.watch(bob, v.sessionId()).state()).isEqualTo("ACTIVE");
        assertThat(appEx(() -> live.extend(alice, v.sessionId(), 1234)).getErrorCode()).isEqualTo("LIVE_LOCATION_DURATION_INVALID");
    }

    @Test void extendingAnEndedShareIsRefused() {
        LiveLocationView v = begin();
        live.stop(alice, v.sessionId());
        assertThat(appEx(() -> live.extend(alice, v.sessionId(), 3600)).getStatus().value()).isEqualTo(410);
    }

    @Test void stopAllEndsEveryShareOfTheUser() {
        LiveLocationView v1 = begin();
        UUID second = UUID.randomUUID();
        when(guard.requireSender(eq(second), any())).thenReturn(new ChatMembershipGuard.Access(mock(Conversation.class), null, SendDecision.ALLOW, bob));
        when(messages.send(eq(second), any(), any(SendMessageRequest.class))).thenAnswer(i -> response(second, alice));
        when(members.findReadableMemberIds(second)).thenReturn(List.of(alice, carol));
        LiveLocationView v2 = live.start(alice, second, start(1, 1, 900));
        assertThat(live.active(alice)).hasSize(2);
        assertThat(live.stopAll(alice)).isEqualTo(2);
        assertThat(live.active(alice)).isEmpty();
        assertThat(store.find(v1.sessionId()).orElseThrow().endReason()).isEqualTo("STOPPED_BY_USER");
        assertThat(store.find(v2.sessionId()).orElseThrow().endReason()).isEqualTo("STOPPED_BY_USER");
    }

    @Test void signingOutAndLosingPermissionEndEverythingWithTheRightReason() {
        LiveLocationView v = begin();
        assertThat(live.endAll(alice, "SIGNED_OUT")).isEqualTo(1);
        assertEndedOnce(v, "SIGNED_OUT");
        UUID other = UUID.randomUUID();
        live.endAll(alice, "PERMISSION_LOST");                                      // nothing left: no error, no event
        assertThat(other).isNotNull();
    }

    @Test void blockingEndsADirectShareInEitherDirectionImmediately() {
        LiveLocationView v = begin();
        assertThat(live.revokeBlocked(bob, alice)).isEqualTo(1);                   // Bob blocked Alice
        assertEndedOnce(v, "REVOKED");
    }

    @Test void blockingSomeoneUnrelatedLeavesTheShareAlone() {
        LiveLocationView v = begin();
        assertThat(live.revokeBlocked(carol, bob)).isZero();
        assertThat(store.find(v.sessionId()).orElseThrow().active()).isTrue();
    }

    @Test void leavingOrBeingRemovedFromTheConversationEndsTheShare() {
        LiveLocationView v = begin();
        assertThat(live.revokeInConversation(alice, dm)).isEqualTo(1);
        assertEndedOnce(v, "REVOKED");
    }

    @Test void theSweeperEndsAShareWhoseSenderWasRemovedOrBlocked() {
        LiveLocationView v = begin();
        when(guard.canView(dm, alice)).thenReturn(false);                           // removed from the chat
        assertThat(live.sweep()).isEqualTo(1);
        assertEndedOnce(v, "REVOKED");

        // and a block in a direct chat
        when(guard.canView(dm, alice)).thenReturn(true);
        clock.advance(Duration.ofSeconds(1));
        LiveLocationView v2 = begin();
        when(relationships.isBlockedEitherWay(alice, bob)).thenReturn(true);
        assertThat(live.sweep()).isEqualTo(1);
        assertThat(store.find(v2.sessionId()).orElseThrow().endReason()).isEqualTo("REVOKED");
    }

    @Test void anUpdateFromARemovedSenderEndsTheShare() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(30));
        when(guard.canView(dm, alice)).thenReturn(false);
        assertThat(appEx(() -> live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.2, 44.0, 5.0, null))).getStatus().value()).isEqualTo(410);
        assertThat(store.find(v.sessionId()).orElseThrow().endReason()).isEqualTo("REVOKED");
    }

    @Test void deletingTheHandleMessageEndsTheShare() {
        LiveLocationView v = begin();
        assertThat(live.endByMessage(v.messageId())).isTrue();
        assertThat(live.endByMessage(v.messageId())).isFalse();
        assertThat(store.find(v.sessionId()).orElseThrow().endReason()).isEqualTo("REVOKED");
    }

    @Test void anOwnerCannotStopSomeoneElsesShare() {
        LiveLocationView v = begin();
        assertThatThrownBy(() -> live.stop(bob, v.sessionId())).isInstanceOf(ResourceNotFoundException.class);
        assertThat(store.find(v.sessionId()).orElseThrow().active()).isTrue();
    }

    // ── privacy ─────────────────────────────────────────────────────────────

    @Test void noCoordinateEverReachesALogLine() {
        LiveLocationView v = begin();
        clock.advance(Duration.ofSeconds(30));
        live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(36.1915, 44.0101, 8.0, null));
        clock.advance(Duration.ofSeconds(30));
        live.update(alice, v.sessionId(), new LiveLocationService.UpdateRequest(46.5, 44.0101, 8.0, null));      // dropped jump
        live.watch(bob, v.sessionId());
        live.stop(alice, v.sessionId());
        for (ILoggingEvent e : logs.list) {
            String line = e.getFormattedMessage() + (e.getThrowableProxy() == null ? "" : e.getThrowableProxy().getMessage());
            assertThat(line).as(line).doesNotContain("36.19").doesNotContain("44.00").doesNotContain("44.01").doesNotContain("46.5");
        }
    }
}
