package ak.dev.nibras.app.chat.location;

import ak.dev.nibras.app.chat.attachments.ChatFeature;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.attachments.ChatMembershipGuard;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.permission.ChatRelationshipService;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Live location (spec §6.4). A live share is a {@code LIVE_LOCATION} message (the visible handle, with no
 * coordinates) plus a {@code chat_live_location_sessions} row; the LATEST position lives only in
 * {@link LivePositionStore} (Redis) and disappears shortly after the share ends. There is no trail.
 *
 * <p>The rules the spec lists are enforced here, on the server: allowed durations, a 10 s floor between updates,
 * a drop of impossible jumps, accepted chats only, the group-size cap, and an immediate end when the sender is
 * blocked, removed from the group, signs out, loses permission or is disabled. Every end carries exactly one
 * reason and emits exactly one {@code live_location.ended} event.</p>
 */
@Slf4j
@Service
public class LiveLocationService {

    private final ChatMediaProperties props;
    private final LiveLocationStore store;
    private final LivePositionStore positions;
    private final ChatMembershipGuard guard;
    private final MessageService messages;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ConversationMemberRepository members;
    private final ChatRelationshipService relationships;
    private final MeterRegistry meters;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public LiveLocationService(ChatMediaProperties props, LiveLocationStore store, LivePositionStore positions,
                               ChatMembershipGuard guard, @Lazy MessageService messages, ChatRealtimeBroadcaster broadcaster,
                               ConversationMemberRepository members, ChatRelationshipService relationships,
                               MeterRegistry meters) {
        this(props, store, positions, guard, messages, broadcaster, members, relationships, meters, Clock.systemUTC());
    }

    /** Test seam: a fixed clock lets the lifecycle tests move time. */
    LiveLocationService(ChatMediaProperties props, LiveLocationStore store, LivePositionStore positions,
                        ChatMembershipGuard guard, MessageService messages, ChatRealtimeBroadcaster broadcaster,
                        ConversationMemberRepository members, ChatRelationshipService relationships,
                        MeterRegistry meters, Clock clock) {
        this.props = props; this.store = store; this.positions = positions; this.guard = guard; this.messages = messages;
        this.broadcaster = broadcaster; this.members = members; this.relationships = relationships; this.meters = meters;
        this.clock = clock;
    }

    public record StartRequest(Double latitude, Double longitude, Double accuracyMeters, Integer durationSeconds,
                               Boolean approximate, Boolean mocked, String caption) {}

    public record UpdateRequest(Double latitude, Double longitude, Double accuracyMeters, Boolean mocked) {}

    /** {@code accepted=false} with a reason is a normal answer (a dropped jump is not an error the client can fix). */
    public record UpdateResult(boolean accepted, String reason, Integer retryAfterSeconds, Instant endsAt, Boolean poorAccuracy) {}

    // ── start ───────────────────────────────────────────────────────────────

    public LiveLocationView start(UUID userId, UUID conversationId, StartRequest req) {
        ChatFeature.LIVE_LOCATION.require(props);
        ChatMediaProperties.Location cfg = props.getLocation();

        ChatMembershipGuard.Access access = guard.requireSender(conversationId, userId);
        // Accepted chats only: never in a Message Request, never with someone the user does not know (§6.7).
        if (access.inMessageRequest()) throw forbidden("LIVE_LOCATION_NOT_ALLOWED", "Live location needs an accepted chat.", "chat.live.not_allowed");
        // BF1: nobody else is ever in "Saved messages" — a live share there would show your position to no one.
        if (access.conversation() != null && access.conversation().isSaved()) {
            throw forbidden("LIVE_LOCATION_NOT_ALLOWED", "Live location needs an accepted chat.", "chat.live.not_allowed");
        }
        if (access.conversation().isGroup()) {
            int size = members.findActiveMemberIds(conversationId).size();
            if (size > cfg.getGroupMaxMembers()) {
                throw forbidden("LIVE_LOCATION_GROUP_TOO_LARGE", "Live location is not available in groups this large.", "chat.live.group_too_large");
            }
        }
        String err = GeoRules.validate(req.latitude(), req.longitude(), req.accuracyMeters());
        if (err != null) throw bad(err, "That location is not valid.", "chat.location.invalid");
        if (Boolean.TRUE.equals(req.mocked()) && "BLOCK".equals(cfg.getMockPolicy())) throw bad("LOCATION_MOCKED", "A spoofed location can't be shared.", "chat.location.mocked");
        int duration = req.durationSeconds() == null ? cfg.getDefaultLiveDurationSeconds() : req.durationSeconds();
        if (!GeoRules.isAllowedLiveDuration(duration, cfg.getLiveDurationsSeconds())) {
            throw bad("LIVE_LOCATION_DURATION_INVALID", "Choose 15 minutes, 1 hour or 8 hours.", "chat.live.duration_invalid");
        }
        List<LiveLocationStore.Session> mine = store.activeByUser(userId);
        if (mine.size() >= cfg.getMaxActiveSessionsPerUser()) {
            throw new AppException("You are sharing your live location in too many chats.", HttpStatus.TOO_MANY_REQUESTS,
                    "LIVE_LOCATION_TOO_MANY", Map.of("i18nKey", "chat.live.too_many"));
        }
        if (store.activeInConversation(userId, conversationId).isPresent()) {
            throw new AppException("You are already sharing your live location here.", HttpStatus.CONFLICT,
                    "LIVE_LOCATION_ALREADY_ACTIVE", Map.of("i18nKey", "chat.live.already_active"));
        }

        UUID sessionId = UUID.randomUUID();
        Instant now = clock.instant();
        Instant endsAt = now.plusSeconds(duration);
        boolean approx = Boolean.TRUE.equals(req.approximate());

        // The message is the handle: it carries NO coordinates (only that a share exists and when it ends).
        LocationDto handle = new LocationDto();
        handle.setLive(true);
        handle.setLivePeriodSeconds(duration);
        handle.setSessionId(sessionId);
        handle.setEndsAt(endsAt);
        if (approx) handle.setApproximate(true);
        if (Boolean.TRUE.equals(req.mocked())) handle.setUnverified(true);
        SendMessageRequest send = new SendMessageRequest();
        send.setClientNonce("live-" + sessionId);
        send.setType(MessageType.LIVE_LOCATION);
        send.setBody(ak.dev.nibras.app.chat.location.TextHygiene.clean(req.caption(), props.getLimits().getCaptionMaxChars()));
        send.setLocation(handle);
        MessageResponse sent;
        try (ak.dev.nibras.app.chat.attachments.ChatMediaHooks.LiveScope ignored = ak.dev.nibras.app.chat.attachments.ChatMediaHooks.liveScope(sessionId)) {
            sent = messages.send(conversationId, userId, send);
        }

        store.insert(sessionId, sent.messageId(), userId, conversationId, approx, endsAt);
        positions.put(sessionId, stored(req.latitude(), req.longitude(), req.accuracyMeters(), approx, now), ttl(endsAt, now));
        meters.counter("chat.live", "event", "started").increment();
        return view(store.find(sessionId).orElseThrow(), true);
    }

    // ── update ──────────────────────────────────────────────────────────────

    public UpdateResult update(UUID userId, UUID sessionId, UpdateRequest req) {
        ChatFeature.LIVE_LOCATION.require(props);
        LiveLocationStore.Session s = ownedActive(userId, sessionId);
        Instant now = clock.instant();
        if (!s.endsAt().isAfter(now)) { end(s, "EXPIRED"); throw ended(); }
        if (!stillAllowed(s)) { end(s, "REVOKED"); throw ended(); }

        ChatMediaProperties.Location cfg = props.getLocation();
        GeoRules.Position next = new GeoRules.Position(nz(req.latitude()), nz(req.longitude()), req.accuracyMeters(), now.toEpochMilli());
        String err = GeoRules.validate(req.latitude(), req.longitude(), req.accuracyMeters());
        if (err != null) throw bad(err, "That location is not valid.", "chat.location.invalid");
        if (Boolean.TRUE.equals(req.mocked()) && "BLOCK".equals(cfg.getMockPolicy())) throw bad("LOCATION_MOCKED", "A spoofed location can't be shared.", "chat.location.mocked");

        LivePositionStore.Stored prevStored = positions.get(sessionId).orElse(null);
        GeoRules.Position prev = prevStored == null ? null
                : new GeoRules.Position(prevStored.lat(), prevStored.lng(), prevStored.accuracyM(), prevStored.epochMs());
        GeoRules.UpdateVerdict v = GeoRules.checkUpdate(prev, next, cfg.getMinUpdateIntervalSeconds(), cfg.getMaxSpeedKmh());
        switch (v) {
            case TOO_SOON -> {
                long wait = Math.max(1, cfg.getMinUpdateIntervalSeconds() - (now.toEpochMilli() - prev.epochMs()) / 1000);
                throw new AppException("Location updates are too frequent.", HttpStatus.TOO_MANY_REQUESTS, "LIVE_LOCATION_TOO_FAST",
                        Map.of("retryAfterSeconds", wait, "i18nKey", "chat.live.too_fast"));
            }
            case IMPOSSIBLE_JUMP -> {
                meters.counter("chat.live", "event", "dropped_jump").increment();
                return new UpdateResult(false, "IMPOSSIBLE_JUMP", null, s.endsAt(), null);     // dropped silently; nothing is stored
            }
            case INVALID -> throw bad(GeoRules.INVALID_COORDINATES, "That location is not valid.", "chat.location.invalid");
            case ACCEPT -> { /* continue */ }
        }

        LivePositionStore.Stored st = stored(req.latitude(), req.longitude(), req.accuracyMeters(), s.approximate(), now);
        positions.put(sessionId, st, ttl(s.endsAt(), now));
        pushToWatchers(s, st, now);
        boolean poor = req.accuracyMeters() != null && req.accuracyMeters() > cfg.getPoorAccuracyMeters();
        return new UpdateResult(true, null, null, s.endsAt(), poor ? Boolean.TRUE : null);
    }

    // ── extend / stop ───────────────────────────────────────────────────────

    public LiveLocationView extend(UUID userId, UUID sessionId, Integer durationSeconds) {
        ChatFeature.LIVE_LOCATION.require(props);
        LiveLocationStore.Session s = ownedActive(userId, sessionId);
        ChatMediaProperties.Location cfg = props.getLocation();
        int d = durationSeconds == null ? cfg.getDefaultLiveDurationSeconds() : durationSeconds;
        if (!GeoRules.isAllowedLiveDuration(d, cfg.getLiveDurationsSeconds())) {
            throw bad("LIVE_LOCATION_DURATION_INVALID", "Choose 15 minutes, 1 hour or 8 hours.", "chat.live.duration_invalid");
        }
        Instant now = clock.instant();
        if (!s.endsAt().isAfter(now)) { end(s, "EXPIRED"); throw ended(); }
        Instant newEnds = now.plusSeconds(d);
        store.extend(sessionId, newEnds);
        positions.get(sessionId).ifPresent(p -> positions.put(sessionId, p, ttl(newEnds, now)));
        return view(store.find(sessionId).orElseThrow(), true);
    }

    public void stop(UUID userId, UUID sessionId) {
        LiveLocationStore.Session s = store.find(sessionId).filter(x -> x.userId().equals(userId))
                .orElseThrow(() -> new ResourceNotFoundException("LiveLocation", "id", sessionId));
        if (s.active()) end(s, "STOPPED_BY_USER");
    }

    /** The handle message was deleted: the share ends with it. */
    public boolean endByMessage(long messageId) {
        return store.findByMessage(messageId).filter(LiveLocationStore.Session::active).map(s -> end(s, "REVOKED")).orElse(false);
    }

    /** Settings → "Stop all". */
    public int stopAll(UUID userId) {
        return endAll(userId, "STOPPED_BY_USER");
    }

    // ── read ────────────────────────────────────────────────────────────────

    public List<LiveLocationView> active(UUID userId) {
        List<LiveLocationView> out = new ArrayList<>();
        for (LiveLocationStore.Session s : store.activeByUser(userId)) out.add(view(s, false));
        return out;
    }

    /** A member opens the map: returns the latest position and registers them as a watcher for pushes. */
    public LiveLocationView watch(UUID viewerId, UUID sessionId) {
        ChatFeature.LIVE_LOCATION.require(props);
        LiveLocationStore.Session s = store.find(sessionId).orElseThrow(() -> new ResourceNotFoundException("LiveLocation", "id", sessionId));
        if (!guard.canView(s.conversationId(), viewerId)) throw new ResourceNotFoundException("LiveLocation", "id", sessionId);
        Instant now = clock.instant();
        if (s.active() && !s.endsAt().isAfter(now)) { end(s, "EXPIRED"); s = store.find(sessionId).orElse(s); }
        if (s.active() && !viewerId.equals(s.userId())) positions.watch(sessionId, viewerId, Duration.ofSeconds(45));
        return view(s, true);
    }

    // ── revocation (called by the events the spec lists) ────────────────────

    /** Sign-out, account disabled/deleted, permission lost. */
    public int endAll(UUID userId, String reason) {
        int n = 0;
        for (LiveLocationStore.Session s : store.activeByUser(userId)) if (end(s, reason)) n++;
        return n;
    }

    /** Removed from / left a group (or a chat deleted): the user's share in THAT conversation ends. */
    public int revokeInConversation(UUID userId, UUID conversationId) {
        return store.activeInConversation(userId, conversationId).map(s -> end(s, "REVOKED") ? 1 : 0).orElse(0);
    }

    /** Every share in a conversation (chat deleted). */
    public int revokeConversation(UUID conversationId) {
        int n = 0;
        for (LiveLocationStore.Session s : store.activeInConversation(conversationId)) if (end(s, "REVOKED")) n++;
        return n;
    }

    /** A blocked B (or the reverse): neither may keep sharing live location with the other in a direct chat. */
    public int revokeBlocked(UUID a, UUID b) {
        int n = 0;
        for (UUID who : List.of(a, b)) {
            UUID other = who.equals(a) ? b : a;
            for (LiveLocationStore.Session s : store.activeByUser(who)) {
                List<UUID> ids = members.findActiveMemberIds(s.conversationId());
                if (ids.size() == 2 && ids.contains(other) && end(s, "REVOKED")) n++;
            }
        }
        return n;
    }

    /** Periodic: expire what ended, and end shares whose sender may no longer share. */
    public int sweep() {
        int n = 0;
        Instant now = clock.instant();
        for (LiveLocationStore.Session s : store.expired(now, 200)) if (end(s, "EXPIRED")) n++;
        for (LiveLocationStore.Session s : store.activeBatch(500)) {
            if (s.active() && !stillAllowed(s) && end(s, "REVOKED")) n++;
        }
        return n;
    }

    // ── internals ───────────────────────────────────────────────────────────

    /** The one place a session ends: CAS in the DB, drop the Redis position, tell the conversation once. */
    boolean end(LiveLocationStore.Session s, String reason) {
        if (!store.end(s.id(), reason)) return false;
        positions.delete(s.id());
        meters.counter("chat.live", "event", "ended", "reason", reason).increment();
        List<UUID> recipients = members.findReadableMemberIds(s.conversationId());
        broadcaster.broadcast(recipients, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.LIVE_LOCATION_ENDED)
                .conversationId(s.conversationId())
                .messageId(s.messageId())
                .liveLocation(new LiveLocationView(s.id(), s.messageId(), s.conversationId(), s.userId(), reason,
                        s.startedAt(), s.endsAt(), s.approximate(), null))
                .build());
        return true;
    }

    private boolean stillAllowed(LiveLocationStore.Session s) {
        if (!guard.canView(s.conversationId(), s.userId())) return false;
        List<UUID> ids = members.findActiveMemberIds(s.conversationId());
        if (ids.size() == 2) {                                        // direct chat: a block in either direction ends it
            UUID other = ids.get(0).equals(s.userId()) ? ids.get(1) : ids.get(0);
            if (relationships.isBlockedEitherWay(s.userId(), other)) return false;
        }
        return true;
    }

    private void pushToWatchers(LiveLocationStore.Session s, LivePositionStore.Stored st, Instant now) {
        Set<UUID> watchers = positions.watchers(s.id());
        watchers.remove(s.userId());
        watchers.removeIf(w -> !guard.canView(s.conversationId(), w));      // a viewer removed meanwhile gets nothing
        if (watchers.isEmpty()) return;
        broadcaster.broadcast(watchers, ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.LIVE_LOCATION_UPDATE)
                .conversationId(s.conversationId())
                .messageId(s.messageId())
                .liveLocation(view(s, st, now))
                .build());
    }

    private LiveLocationView view(LiveLocationStore.Session s, boolean withPosition) {
        Instant now = clock.instant();
        LivePositionStore.Stored st = withPosition && s.active() ? positions.get(s.id()).orElse(null) : null;
        return view(s, st, now);
    }

    private LiveLocationView view(LiveLocationStore.Session s, LivePositionStore.Stored st, Instant now) {
        LiveLocationView.Position pos = st == null ? null : new LiveLocationView.Position(st.lat(), st.lng(), st.accuracyM(),
                Instant.ofEpochMilli(st.epochMs()),
                GeoRules.freshness(st.epochMs(), now.toEpochMilli(), props.getLocation().getStaleAfterSeconds()).name());
        return new LiveLocationView(s.id(), s.messageId(), s.conversationId(), s.userId(), s.active() ? "ACTIVE" : s.endReason(),
                s.startedAt(), s.endsAt(), s.approximate(), pos);
    }

    private LivePositionStore.Stored stored(Double lat, Double lng, Double acc, boolean approximate, Instant now) {
        int dec = props.getLocation().getApproximateDecimals();
        double la = approximate ? GeoRules.round(lat, dec) : lat;
        double lo = approximate ? GeoRules.round(lng, dec) : lng;
        return new LivePositionStore.Stored(la, lo, acc, now.toEpochMilli());
    }

    private Duration ttl(Instant endsAt, Instant now) {
        return Duration.between(now, endsAt).plusSeconds(props.getLocation().getRedisGraceSeconds());
    }

    private LiveLocationStore.Session ownedActive(UUID userId, UUID sessionId) {
        LiveLocationStore.Session s = store.find(sessionId).filter(x -> x.userId().equals(userId))
                .orElseThrow(() -> new ResourceNotFoundException("LiveLocation", "id", sessionId));
        if (!s.active()) throw ended();
        return s;
    }

    private static double nz(Double d) { return d == null ? Double.NaN : d; }

    private static AppException ended() {
        return new AppException("This live location has ended.", HttpStatus.GONE, "LIVE_LOCATION_ENDED", Map.of("i18nKey", "chat.live.ended"));
    }

    private static ForbiddenException forbidden(String code, String msg, String i18nKey) { return new ForbiddenException(msg, code); }

    private static BadRequestException bad(String code, String msg, String i18nKey) {
        return new BadRequestException(msg, code, Map.of("i18nKey", i18nKey));
    }
}
