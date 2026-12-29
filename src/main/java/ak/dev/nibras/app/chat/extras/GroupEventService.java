package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.group.GroupI18n;
import ak.dev.nibras.app.chat.group.GroupSendPolicy;
import ak.dev.nibras.app.chat.group.GroupStore;
import ak.dev.nibras.app.chat.location.LocationPayloads;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatNotificationService;
import ak.dev.nibras.app.chat.service.SystemMessageService;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * BF1: group events (title, time, place, RSVP, reminder) and meeting points (a pinned place people confirm) — spec §8
 * P3. A group-only feature: it answers 400 {@code GROUP_ONLY} in direct chats.
 *
 * <ul>
 *   <li><b>Permissions.</b> Creating either one follows the group's "Create polls" permission (the same kind of
 *       interactive post) plus announcement / read-only mode; attaching a place additionally follows "Send media,
 *       voice, files" (a place is a location). Changing or cancelling: the organizer or a group admin. Answering: any
 *       member who can read the group.</li>
 *   <li><b>Timeline.</b> Each event posts a localizable SYSTEM line ({@code chat.group.event_created} …) whose
 *       {@code systemParams} carry {@code eventId}; clients render the card from {@code GET …/events/{id}}.</li>
 *   <li><b>Reminder.</b> {@code remindMinutesBefore} (0, 10, 30, 60, 1440 by default) — at that time everyone who
 *       answered GOING or MAYBE (and the organizer) gets a notification. Exactly once across instances.</li>
 *   <li><b>Place.</b> Validated exactly like a static location pin; coordinates are personal data — never logged,
 *       visible to members only, deleted with the event.</li>
 * </ul>
 */
@Slf4j
@Service
public class GroupEventService {

    public enum Kind { EVENT, MEETING_POINT }

    /** EVENT answers: GOING | MAYBE | NOT_GOING; MEETING_POINT answers: CONFIRMED | NOT_GOING. */
    static final Set<String> EVENT_RESPONSES = Set.of("GOING", "MAYBE", "NOT_GOING");
    static final Set<String> MEETING_RESPONSES = Set.of("CONFIRMED", "NOT_GOING");

    public record EventRequest(String kind, String title, String description, Instant startsAt, Instant endsAt,
                               LocationDto place, Integer remindMinutesBefore, Integer version) {}

    public record EventView(UUID id, UUID conversationId, Long messageId, UUID creatorId, String kind, String title,
                            String description, Instant startsAt, Instant endsAt, LocationDto place,
                            Integer remindMinutesBefore, boolean cancelled, boolean ended, int version,
                            Map<String, Integer> counts, String myResponse, Map<UUID, String> responses,
                            boolean canEdit, Instant createdAt, Instant updatedAt) {}

    private final ChatExtrasProperties props;
    private final ChatMediaProperties media;
    private final GroupEventStore store;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final GroupSendPolicy sendPolicy;
    private final GroupStore groupStore;
    private final SystemMessageService systemMessages;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatNotificationService notifications;
    private final UserRepository users;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public GroupEventService(ChatExtrasProperties props, ChatMediaProperties media, GroupEventStore store,
                             ConversationRepository conversations, ConversationMemberRepository members,
                             GroupSendPolicy sendPolicy, GroupStore groupStore, SystemMessageService systemMessages,
                             ChatRealtimeBroadcaster broadcaster, ChatNotificationService notifications,
                             UserRepository users, ObjectMapper json, MeterRegistry meters) {
        this(props, media, store, conversations, members, sendPolicy, groupStore, systemMessages, broadcaster,
                notifications, users, json, meters, Clock.systemUTC());
    }

    GroupEventService(ChatExtrasProperties props, ChatMediaProperties media, GroupEventStore store,
                      ConversationRepository conversations, ConversationMemberRepository members,
                      GroupSendPolicy sendPolicy, GroupStore groupStore, SystemMessageService systemMessages,
                      ChatRealtimeBroadcaster broadcaster, ChatNotificationService notifications,
                      UserRepository users, ObjectMapper json, MeterRegistry meters, Clock clock) {
        this.props = props; this.media = media; this.store = store; this.conversations = conversations;
        this.members = members; this.sendPolicy = sendPolicy; this.groupStore = groupStore;
        this.systemMessages = systemMessages; this.broadcaster = broadcaster; this.notifications = notifications;
        this.users = users; this.json = json; this.meters = meters; this.clock = clock;
    }

    // ── create ──────────────────────────────────────────────────────────────

    public EventView create(UUID conversationId, UUID userId, EventRequest req) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        ConversationMember me = requireActive(conversationId, userId);
        Kind kind = parseKind(req.kind());
        sendPolicy.authorize(c, me, "POLL", null, true);                     // "Create polls" + announcement / read-only
        LocationDto place = validatePlace(kind, req.place());
        if (place != null) sendPolicy.authorize(c, me, "LOCATION", null, false);   // "Send media, voice, files"
        validateTimes(kind, req.startsAt(), req.endsAt());
        String title = validTitle(req.title());
        String description = validDescription(req.description());
        Integer remind = reminder(kind, req.remindMinutesBefore(), req.startsAt());
        if (store.countActive(conversationId) >= props.getEvents().getMaxActivePerGroup()) {
            throw new BadRequestException("This group has too many upcoming events.", "EVENT_LIMIT",
                    Map.of("i18nKey", "chat.event.limit", "max", props.getEvents().getMaxActivePerGroup()));
        }
        UUID id = UUID.randomUUID();
        Instant due = dueAt(req.startsAt(), remind);
        store.insert(new GroupEventStore.EventRow(id, conversationId, null, userId, kind.name(), title, description,
                req.startsAt(), req.endsAt(), placeJson(place), remind, due, null, null, 0, null, null));
        if (kind == Kind.MEETING_POINT) store.rsvp(id, userId, "CONFIRMED");
        else store.rsvp(id, userId, "GOING");

        // A localizable timeline line that carries the event id (clients draw the card from GET …/events/{id}).
        String key = kind == Kind.MEETING_POINT ? "chat.group.meeting_point_created" : "chat.group.event_created";
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(userId));
        p.put("title", title);
        p.put("eventId", id.toString());
        try {
            long messageId = systemMessages.write(conversationId, SystemEventType.EVENT_CREATED, userId,
                    GroupI18n.english(key, p), GroupI18n.paramsJson(key, p), null, null);
            store.setMessageId(id, messageId);
        } catch (RuntimeException e) {
            log.warn("[CHAT-EVENT] timeline line for event {} failed: {}", id, e.toString());
        }
        audit(conversationId, userId, kind == Kind.MEETING_POINT ? "MEETING_POINT_CREATED" : "EVENT_CREATED", id);
        meters.counter("chat.group.event", "action", "created", "kind", kind.name()).increment();
        EventView v = view(store.find(id).orElseThrow(), userId, c);
        emit(conversationId, "CREATED", v);
        return v;
    }

    // ── read ────────────────────────────────────────────────────────────────

    public List<EventView> list(UUID conversationId, UUID userId, boolean includePast, int limit) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        requireReader(conversationId, userId);
        int n = Math.max(1, Math.min(limit, 100));
        List<EventView> out = new ArrayList<>();
        for (GroupEventStore.EventRow r : store.list(conversationId, includePast, n)) out.add(view(r, userId, c));
        return out;
    }

    public EventView get(UUID conversationId, UUID eventId, UUID userId) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        requireReader(conversationId, userId);
        return view(requireEvent(conversationId, eventId), userId, c);
    }

    // ── change / cancel ─────────────────────────────────────────────────────

    public EventView update(UUID conversationId, UUID eventId, UUID userId, EventRequest req) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        ConversationMember me = requireActive(conversationId, userId);
        GroupEventStore.EventRow e = requireEvent(conversationId, eventId);
        requireOrganizerOrAdmin(e, me);
        if (e.cancelledAt() != null) throw gone("EVENT_CANCELLED", "This event has been cancelled.", "chat.event.cancelled");
        Kind kind = Kind.valueOf(e.kind());
        String title = req.title() == null ? e.title() : validTitle(req.title());
        String description = req.description() == null ? e.description() : validDescription(req.description());
        Instant starts = req.startsAt() == null ? e.startsAt() : req.startsAt();
        Instant ends = req.endsAt() == null ? e.endsAt() : req.endsAt();
        if (req.startsAt() != null || req.endsAt() != null) validateTimes(kind, starts, ends);
        String placeJson = e.placeJson();
        if (req.place() != null) {
            LocationDto place = validatePlace(kind, req.place());
            sendPolicy.authorize(c, me, "LOCATION", null, false);
            placeJson = placeJson(place);
        }
        Integer remind = req.remindMinutesBefore() == null ? e.remindMinutesBefore() : reminder(kind, req.remindMinutesBefore(), starts);
        int expected = req.version() == null ? e.version() : req.version();
        if (!store.update(eventId, expected, title, description, starts, ends, placeJson, remind, dueAt(starts, remind))) {
            throw new AppException("This event was changed by someone else. Reload and try again.", HttpStatus.CONFLICT,
                    "EVENT_VERSION_CONFLICT", Map.of("i18nKey", "chat.event.conflict", "currentVersion", e.version()));
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(userId));
        p.put("title", title);
        p.put("eventId", eventId.toString());
        safeSystem(conversationId, SystemEventType.EVENT_UPDATED, userId, "chat.group.event_updated", p);
        audit(conversationId, userId, "EVENT_UPDATED", eventId);
        EventView v = view(store.find(eventId).orElseThrow(), userId, c);
        emit(conversationId, "UPDATED", v);
        return v;
    }

    public void cancel(UUID conversationId, UUID eventId, UUID userId) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        ConversationMember me = requireActive(conversationId, userId);
        GroupEventStore.EventRow e = requireEvent(conversationId, eventId);
        requireOrganizerOrAdmin(e, me);
        if (!store.cancel(eventId)) return;                                  // already cancelled: idempotent
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("actor", label(userId));
        p.put("title", e.title());
        p.put("eventId", eventId.toString());
        safeSystem(conversationId, SystemEventType.EVENT_CANCELLED, userId, "chat.group.event_cancelled", p);
        audit(conversationId, userId, "EVENT_CANCELLED", eventId);
        meters.counter("chat.group.event", "action", "cancelled", "kind", e.kind()).increment();
        emit(conversationId, "CANCELLED", view(store.find(eventId).orElseThrow(), userId, c));
    }

    // ── answers ─────────────────────────────────────────────────────────────

    public EventView respond(UUID conversationId, UUID eventId, UUID userId, String response) {
        requireEnabled();
        Conversation c = requireGroup(conversationId);
        requireReader(conversationId, userId);
        GroupEventStore.EventRow e = requireEvent(conversationId, eventId);
        if (e.cancelledAt() != null) throw gone("EVENT_CANCELLED", "This event has been cancelled.", "chat.event.cancelled");
        if (ended(e)) throw gone("EVENT_ENDED", "This event has already ended.", "chat.event.ended");
        String r = response == null ? "" : response.trim().toUpperCase(java.util.Locale.ROOT);
        Set<String> allowed = Kind.MEETING_POINT.name().equals(e.kind()) ? MEETING_RESPONSES : EVENT_RESPONSES;
        if ("NONE".equals(r)) {
            store.clearRsvp(eventId, userId);
        } else if (!allowed.contains(r)) {
            throw new BadRequestException("Answer with one of " + String.join(", ", allowed) + ".", "EVENT_RESPONSE_INVALID",
                    Map.of("i18nKey", "chat.event.response_invalid", "allowed", List.copyOf(allowed)));
        } else {
            store.rsvp(eventId, userId, r);
        }
        EventView v = view(store.find(eventId).orElseThrow(), userId, c);
        emit(conversationId, "RSVP", v);
        return v;
    }

    // ── reminders ───────────────────────────────────────────────────────────

    @Scheduled(fixedDelayString = "${nibras.chat.extras.events.reminder-sweep-seconds:60}000", initialDelay = 90_000L)
    public void sendDueReminders() {
        if (!props.getEvents().isEnabled()) return;
        try {
            for (GroupEventStore.EventRow e : store.dueReminders(clock.instant(), 100)) {
                if (!store.claimReminder(e.id())) continue;                  // another instance took it
                remind(e);
            }
        } catch (RuntimeException ex) {
            log.warn("[CHAT-EVENT] reminder sweep failed: {}", ex.toString());
        }
    }

    void remind(GroupEventStore.EventRow e) {
        List<UUID> readable = members.findReadableMemberIds(e.conversationId());
        List<UUID> targets = new ArrayList<>(store.responders(e.id(), List.of("GOING", "MAYBE", "CONFIRMED")));
        if (!targets.contains(e.creatorId())) targets.add(e.creatorId());
        targets.retainAll(readable);                                          // left / removed members are not reminded
        String preview = Kind.MEETING_POINT.name().equals(e.kind())
                ? "Meeting point: " + e.title()
                : "Starts in " + e.remindMinutesBefore() + " min: " + e.title();
        for (UUID r : targets) {
            try { notifications.notifyNewMessage(r, e.creatorId(), e.conversationId(), "Event", preview); }
            catch (RuntimeException ex) { log.debug("[CHAT-EVENT] reminder to {} failed: {}", r, ex.toString()); }
        }
        meters.counter("chat.group.event", "action", "reminded").increment(targets.size());
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private EventView view(GroupEventStore.EventRow e, UUID viewerId, Conversation c) {
        Map<String, Integer> counts = store.counts(e.id());
        String mine = store.responseOf(e.id(), viewerId).orElse(null);
        // Names of who answered only in small groups (same rule as "message info", §7.5); larger groups see counts.
        Map<UUID, String> responses = c.getMemberCount() <= 50 ? store.all(e.id()) : null;
        boolean canEdit = viewerId.equals(e.creatorId())
                || members.findMember(e.conversationId(), viewerId).map(ConversationMember::isAdminOrOwner).orElse(false);
        return new EventView(e.id(), e.conversationId(), e.messageId(), e.creatorId(), e.kind(), e.title(), e.description(),
                e.startsAt(), e.endsAt(), parsePlace(e.placeJson()), e.remindMinutesBefore(), e.cancelledAt() != null,
                ended(e), e.version(), counts, mine, responses, canEdit, e.createdAt(), e.updatedAt());
    }

    boolean ended(GroupEventStore.EventRow e) {
        Instant end = e.endsAt() != null ? e.endsAt() : e.startsAt();
        if (end == null) return false;
        // An event without an end counts as over 6 hours after it starts.
        if (e.endsAt() == null) end = end.plus(Duration.ofHours(6));
        return end.isBefore(clock.instant());
    }

    static Kind parseKind(String raw) {
        if (raw == null || raw.isBlank()) return Kind.EVENT;
        try { return Kind.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) {
            throw new BadRequestException("kind must be EVENT or MEETING_POINT.", "EVENT_KIND_INVALID");
        }
    }

    private LocationDto validatePlace(Kind kind, LocationDto place) {
        if (place == null) {
            if (kind == Kind.MEETING_POINT) throw new BadRequestException("A meeting point needs a place.", "EVENT_PLACE_REQUIRED",
                    Map.of("i18nKey", "chat.event.place_required"));
            return null;
        }
        place.setLive(false);
        return LocationPayloads.prepareStatic(place, media.getLocation());
    }

    void validateTimes(Kind kind, Instant startsAt, Instant endsAt) {
        Instant now = clock.instant();
        if (kind == Kind.EVENT && startsAt == null) {
            throw new BadRequestException("Choose a start time in the future.", "EVENT_TIME_INVALID", Map.of("i18nKey", "chat.event.start_future"));
        }
        if (startsAt != null && startsAt.isBefore(now.minus(Duration.ofMinutes(1)))) {
            throw new BadRequestException("Choose a start time in the future.", "EVENT_TIME_INVALID", Map.of("i18nKey", "chat.event.start_future"));
        }
        int days = props.getEvents().getMaxDaysAhead();
        if (startsAt != null && startsAt.isAfter(now.plus(Duration.ofDays(days)))) {
            throw new BadRequestException("Events can be planned at most " + days + " days ahead.", "EVENT_TOO_FAR",
                    Map.of("i18nKey", "chat.event.too_far", "maxDaysAhead", days));
        }
        if (endsAt != null && (startsAt == null || !endsAt.isAfter(startsAt))) {
            throw new BadRequestException("The end must be after the start.", "EVENT_TIME_INVALID", Map.of("i18nKey", "chat.event.end_after_start"));
        }
    }

    private String validTitle(String raw) {
        String t = raw == null ? "" : raw.strip();
        int max = props.getEvents().getTitleMaxChars();
        if (t.isEmpty() || t.codePointCount(0, t.length()) > max) {
            throw new BadRequestException("The event title is required (at most " + max + " characters).", "EVENT_TITLE_INVALID",
                    Map.of("i18nKey", "chat.event.title_invalid", "max", max));
        }
        return t;
    }

    private String validDescription(String raw) {
        if (raw == null) return null;
        String d = raw.strip();
        int max = props.getEvents().getDescriptionMaxChars();
        if (d.codePointCount(0, d.length()) > max) {
            throw new BadRequestException("The description can be at most " + max + " characters.", "EVENT_DESCRIPTION_INVALID",
                    Map.of("i18nKey", "chat.event.description_invalid", "max", max));
        }
        return d.isEmpty() ? null : d;
    }

    private Integer reminder(Kind kind, Integer requested, Instant startsAt) {
        if (kind == Kind.MEETING_POINT || startsAt == null) return null;
        int m = requested == null ? props.getEvents().getDefaultReminderMinutes() : requested;
        if (!props.getEvents().getReminderMinutes().contains(m)) {
            throw new BadRequestException("Choose a reminder of " + props.getEvents().getReminderMinutes() + " minutes.",
                    "EVENT_REMINDER_INVALID", Map.of("i18nKey", "chat.event.reminder_invalid", "allowed", props.getEvents().getReminderMinutes()));
        }
        return m == 0 ? null : m;
    }

    static Instant dueAt(Instant startsAt, Integer remindMinutes) {
        return startsAt == null || remindMinutes == null || remindMinutes <= 0 ? null : startsAt.minus(Duration.ofMinutes(remindMinutes));
    }

    private String placeJson(LocationDto place) {
        if (place == null) return null;
        try { return json.writeValueAsString(place); }
        catch (Exception e) { throw new BadRequestException("That location is not valid.", "INVALID_COORDINATES"); }
    }

    private LocationDto parsePlace(String raw) {
        if (raw == null) return null;
        try { return json.readValue(raw, LocationDto.class); }
        catch (Exception e) { return null; }
    }

    private void requireEnabled() {
        if (!props.getEvents().isEnabled()) {
            throw new AppException("This feature is not available right now.", HttpStatus.NOT_FOUND, "CHAT_FEATURE_DISABLED",
                    Map.of("feature", "GROUP_EVENTS", "i18nKey", "chat.feature.disabled"));
        }
    }

    private Conversation requireGroup(UUID conversationId) {
        Conversation c = conversations.findById(conversationId).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        if (!c.isGroup()) throw new BadRequestException("This action only applies to group conversations.", "GROUP_ONLY");
        return c;
    }

    private ConversationMember requireActive(UUID conversationId, UUID userId) {
        return members.findMember(conversationId, userId).filter(m -> m.getStatus() == MemberStatus.ACTIVE)
                .orElseThrow(() -> new ForbiddenException("You are not an active member of this conversation.", "NOT_A_MEMBER"));
    }

    private ConversationMember requireReader(UUID conversationId, UUID userId) {
        return members.findMember(conversationId, userId).filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException("You are not a member of this conversation.", "NOT_A_MEMBER"));
    }

    private GroupEventStore.EventRow requireEvent(UUID conversationId, UUID eventId) {
        return store.find(eventId).filter(e -> e.conversationId().equals(conversationId))
                .orElseThrow(() -> new ResourceNotFoundException("Event", "id", eventId));
    }

    private static void requireOrganizerOrAdmin(GroupEventStore.EventRow e, ConversationMember me) {
        if (!e.creatorId().equals(me.getId().getUserId()) && !me.isAdminOrOwner()) {
            throw new ForbiddenException("Only the organizer or an admin can change this event.", "EVENT_FORBIDDEN");
        }
    }

    private String label(UUID userId) {
        return users.findById(userId).map(User::getUsername).map(u -> "@" + u).orElse("Someone");
    }

    private void safeSystem(UUID cid, SystemEventType type, UUID actor, String key, Map<String, Object> p) {
        try { systemMessages.write(cid, type, actor, GroupI18n.english(key, p), GroupI18n.paramsJson(key, p), null, null); }
        catch (RuntimeException e) { log.warn("[CHAT-EVENT] timeline line failed: {}", e.toString()); }
    }

    private void audit(UUID cid, UUID actor, String action, UUID eventId) {
        try { groupStore.audit(cid, actor, action, null, "{\"eventId\":\"" + eventId + "\"}"); }
        catch (RuntimeException e) { log.debug("[CHAT-EVENT] audit skipped: {}", e.toString()); }
    }

    private void emit(UUID cid, String change, EventView v) {
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("change", change);
            // A broadcast goes to everyone: drop the actor-specific fields (each client re-reads its own answer).
            p.put("event", new EventView(v.id(), v.conversationId(), v.messageId(), v.creatorId(), v.kind(), v.title(),
                    v.description(), v.startsAt(), v.endsAt(), v.place(), v.remindMinutesBefore(), v.cancelled(), v.ended(),
                    v.version(), v.counts(), null, v.responses(), false, v.createdAt(), v.updatedAt()));
            broadcaster.broadcast(members.findReadableMemberIds(cid), ChatRealtimeEvent.builder()
                    .eventType(ChatRealtimeEventType.GROUP_EVENT).conversationId(cid).payload(p).build());
        } catch (RuntimeException e) {
            log.debug("[CHAT-EVENT] realtime emit failed: {}", e.toString());
        }
    }

    private static AppException gone(String code, String message, String i18nKey) {
        return new AppException(message, HttpStatus.GONE, code, Map.of("i18nKey", i18nKey));
    }
}
