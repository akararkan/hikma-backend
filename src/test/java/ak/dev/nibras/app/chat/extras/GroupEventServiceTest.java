package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.dto.request.LocationDto;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.entity.ConversationMemberId;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.group.GroupSendPolicy;
import ak.dev.nibras.app.chat.group.GroupStore;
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
import ak.dev.nibras.app.user.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** BF1: group events and meeting points — permissions, validation, optimistic changes, answers, reminders. */
class GroupEventServiceTest {

    ChatExtrasProperties props = new ChatExtrasProperties();
    ChatMediaProperties media = new ChatMediaProperties();
    GroupEventStore store = mock(GroupEventStore.class);
    ConversationRepository conversations = mock(ConversationRepository.class);
    ConversationMemberRepository members = mock(ConversationMemberRepository.class);
    GroupSendPolicy sendPolicy = mock(GroupSendPolicy.class);
    GroupStore groupStore = mock(GroupStore.class);
    SystemMessageService systemMessages = mock(SystemMessageService.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    ChatNotificationService notifications = mock(ChatNotificationService.class);
    UserRepository users = mock(UserRepository.class);
    final Instant now = Instant.parse("2026-12-20T10:00:00Z");
    GroupEventService svc;

    final UUID conv = UUID.randomUUID(), organizer = UUID.randomUUID(), member = UUID.randomUUID(), admin = UUID.randomUUID();
    Conversation group;

    @BeforeEach
    void setUp() {
        svc = new GroupEventService(props, media, store, conversations, members, sendPolicy, groupStore, systemMessages,
                broadcaster, notifications, users, new ObjectMapper().findAndRegisterModules(), new SimpleMeterRegistry(),
                Clock.fixed(now, ZoneOffset.UTC));
        group = Conversation.builder().id(conv).type(ConversationType.GROUP).ownerId(admin).memberCount(10).build();
        when(conversations.findById(conv)).thenReturn(Optional.of(group));
        stubMember(organizer, MemberRole.MEMBER, MemberStatus.ACTIVE);
        stubMember(member, MemberRole.MEMBER, MemberStatus.ACTIVE);
        stubMember(admin, MemberRole.OWNER, MemberStatus.ACTIVE);
        when(users.findById(any())).thenReturn(Optional.empty());
        when(systemMessages.write(any(), any(), any(), any(), any(), any(), any())).thenReturn(99L);
        when(members.findReadableMemberIds(conv)).thenReturn(List.of(organizer, member, admin));
    }

    private void stubMember(UUID id, MemberRole role, MemberStatus status) {
        ConversationMember m = ConversationMember.builder().id(new ConversationMemberId(conv, id)).role(role).status(status).build();
        when(members.findMember(conv, id)).thenReturn(Optional.of(m));
    }

    private static LocationDto place() {
        LocationDto l = new LocationDto();
        l.setLatitude(36.19);
        l.setLongitude(44.01);
        l.setName("Library");
        return l;
    }

    private GroupEventService.EventRequest event(Instant starts) {
        return new GroupEventService.EventRequest("EVENT", "Study circle", null, starts, null, null, 30, null);
    }

    private GroupEventStore.EventRow stored(UUID id, UUID creator, String kind, Instant starts, int version) {
        return new GroupEventStore.EventRow(id, conv, 99L, creator, kind, "Study circle", null, starts, null, null, 30,
                starts == null ? null : starts.minus(Duration.ofMinutes(30)), null, null, version, now, now);
    }

    // ── create ──────────────────────────────────────────────────────────────

    @Test
    void createPostsATimelineLineAndTheOrganizerIsGoing() {
        Instant starts = now.plus(Duration.ofDays(2));
        when(store.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), organizer, "EVENT", starts, 0)));
        GroupEventService.EventView v = svc.create(conv, organizer, event(starts));

        ArgumentCaptor<GroupEventStore.EventRow> row = ArgumentCaptor.forClass(GroupEventStore.EventRow.class);
        verify(store).insert(row.capture());
        assertEquals(starts.minus(Duration.ofMinutes(30)), row.getValue().reminderDueAt());
        verify(store).rsvp(row.getValue().id(), organizer, "GOING");
        verify(sendPolicy).authorize(eq(group), any(), eq("POLL"), isNull(), eq(true));
        ArgumentCaptor<String> params = ArgumentCaptor.forClass(String.class);
        verify(systemMessages).write(eq(conv), any(), eq(organizer), anyString(), params.capture(), isNull(), isNull());
        assertTrue(params.getValue().contains("chat.group.event_created"));
        assertTrue(params.getValue().contains(row.getValue().id().toString()), "the line carries the event id");
        verify(store).setMessageId(row.getValue().id(), 99L);
        ArgumentCaptor<ChatRealtimeEvent> evt = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster).broadcast(any(), evt.capture());
        assertEquals(ChatRealtimeEventType.GROUP_EVENT, evt.getValue().getEventType());
        assertEquals("CREATED", evt.getValue().getPayload().get("change"));
        assertTrue(v.canEdit());
    }

    @Test
    void theGroupsPollPermissionGovernsCreation() {
        doThrow(new ForbiddenException("Only admins can create polls in this group.", "POLLS_ADMINS_ONLY"))
                .when(sendPolicy).authorize(any(), any(), eq("POLL"), any(), anyBoolean());
        assertThrows(ForbiddenException.class, () -> svc.create(conv, member, event(now.plus(Duration.ofDays(1)))));
        verify(store, never()).insert(any());
    }

    @Test
    void aPlaceAlsoNeedsTheMediaPermissionAndIsValidated() {
        Instant starts = now.plus(Duration.ofDays(1));
        when(store.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), organizer, "EVENT", starts, 0)));
        svc.create(conv, organizer, new GroupEventService.EventRequest("EVENT", "Walk", null, starts, null, place(), 0, null));
        verify(sendPolicy).authorize(eq(group), any(), eq("LOCATION"), isNull(), eq(false));
        ArgumentCaptor<GroupEventStore.EventRow> row = ArgumentCaptor.forClass(GroupEventStore.EventRow.class);
        verify(store).insert(row.capture());
        assertTrue(row.getValue().placeJson().contains("36.19"));
        assertNull(row.getValue().reminderDueAt(), "reminder 0 = none");

        LocationDto bad = place();
        bad.setLatitude(123.0);
        assertThrows(BadRequestException.class, () ->
                svc.create(conv, organizer, new GroupEventService.EventRequest("EVENT", "Walk", null, starts, null, bad, 0, null)));
    }

    @Test
    void aMeetingPointNeedsAPlaceAndItsCreatorConfirms() {
        assertEquals("EVENT_PLACE_REQUIRED", assertThrows(BadRequestException.class, () ->
                svc.create(conv, organizer, new GroupEventService.EventRequest("MEETING_POINT", "Gate 3", null, null, null, null, null, null)))
                .getErrorCode());
        when(store.find(any())).thenAnswer(i -> Optional.of(stored(i.getArgument(0), organizer, "MEETING_POINT", null, 0)));
        svc.create(conv, organizer, new GroupEventService.EventRequest("MEETING_POINT", "Gate 3", null, null, null, place(), null, null));
        ArgumentCaptor<GroupEventStore.EventRow> row = ArgumentCaptor.forClass(GroupEventStore.EventRow.class);
        verify(store).insert(row.capture());
        verify(store).rsvp(row.getValue().id(), organizer, "CONFIRMED");
        assertNull(row.getValue().remindMinutesBefore(), "meeting points have no reminder");
    }

    @Test
    void timeTitleAndReminderAreValidated() {
        assertEquals("EVENT_TIME_INVALID", assertThrows(BadRequestException.class,
                () -> svc.create(conv, organizer, event(null))).getErrorCode());
        assertEquals("EVENT_TIME_INVALID", assertThrows(BadRequestException.class,
                () -> svc.create(conv, organizer, event(now.minus(Duration.ofHours(1))))).getErrorCode());
        assertEquals("EVENT_TOO_FAR", assertThrows(BadRequestException.class,
                () -> svc.create(conv, organizer, event(now.plus(Duration.ofDays(400))))).getErrorCode());
        Instant s = now.plus(Duration.ofDays(1));
        assertEquals("EVENT_TIME_INVALID", assertThrows(BadRequestException.class, () -> svc.create(conv, organizer,
                new GroupEventService.EventRequest("EVENT", "x", null, s, s.minusSeconds(1), null, 30, null))).getErrorCode());
        assertEquals("EVENT_TITLE_INVALID", assertThrows(BadRequestException.class, () -> svc.create(conv, organizer,
                new GroupEventService.EventRequest("EVENT", "  ", null, s, null, null, 30, null))).getErrorCode());
        assertEquals("EVENT_REMINDER_INVALID", assertThrows(BadRequestException.class, () -> svc.create(conv, organizer,
                new GroupEventService.EventRequest("EVENT", "x", null, s, null, null, 7, null))).getErrorCode());
        assertEquals("EVENT_KIND_INVALID", assertThrows(BadRequestException.class, () -> svc.create(conv, organizer,
                new GroupEventService.EventRequest("PARTY", "x", null, s, null, null, 30, null))).getErrorCode());
    }

    @Test
    void tooManyUpcomingEventsIsRefused() {
        when(store.countActive(conv)).thenReturn(20);
        assertEquals("EVENT_LIMIT", assertThrows(BadRequestException.class,
                () -> svc.create(conv, organizer, event(now.plus(Duration.ofDays(1))))).getErrorCode());
    }

    @Test
    void groupOnlyAndActiveMembersOnly() {
        UUID dm = UUID.randomUUID();
        when(conversations.findById(dm)).thenReturn(Optional.of(Conversation.builder().id(dm).type(ConversationType.DIRECT).build()));
        assertEquals("GROUP_ONLY", assertThrows(BadRequestException.class,
                () -> svc.create(dm, organizer, event(now.plus(Duration.ofDays(1))))).getErrorCode());
        UUID gone = UUID.randomUUID();
        stubMember(gone, MemberRole.MEMBER, MemberStatus.LEFT);
        assertThrows(ForbiddenException.class, () -> svc.create(conv, gone, event(now.plus(Duration.ofDays(1)))));
        assertThrows(ForbiddenException.class, () -> svc.list(conv, gone, false, 10));
    }

    // ── change ──────────────────────────────────────────────────────────────

    @Test
    void onlyTheOrganizerOrAnAdminMayChangeOrCancel() {
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.of(stored(id, organizer, "EVENT", now.plus(Duration.ofDays(1)), 0)));
        GroupEventService.EventRequest rename = new GroupEventService.EventRequest(null, "Renamed", null, null, null, null, null, 0);
        assertEquals("EVENT_FORBIDDEN", assertThrows(ForbiddenException.class, () -> svc.update(conv, id, member, rename)).getErrorCode());
        assertThrows(ForbiddenException.class, () -> svc.cancel(conv, id, member));
        when(store.update(eq(id), eq(0), eq("Renamed"), any(), any(), any(), any(), any(), any())).thenReturn(true);
        svc.update(conv, id, admin, rename);                               // the owner may
        when(store.cancel(id)).thenReturn(true);
        svc.cancel(conv, id, organizer);                                   // the organizer may
        verify(store).cancel(id);
    }

    @Test
    void aConcurrentChangeIsAConflictNotALostUpdate() {
        UUID id = UUID.randomUUID();
        when(store.find(id)).thenReturn(Optional.of(stored(id, organizer, "EVENT", now.plus(Duration.ofDays(1)), 3)));
        when(store.update(any(), anyInt(), any(), any(), any(), any(), any(), any(), any())).thenReturn(false);
        AppException e = assertThrows(AppException.class, () -> svc.update(conv, id, organizer,
                new GroupEventService.EventRequest(null, "x", null, null, null, null, null, 2)));
        assertEquals("EVENT_VERSION_CONFLICT", e.getErrorCode());
        assertEquals(409, e.getStatus().value());
    }

    @Test
    void anEventOfAnotherConversationIsNotFound() {
        UUID id = UUID.randomUUID();
        GroupEventStore.EventRow other = new GroupEventStore.EventRow(id, UUID.randomUUID(), null, organizer, "EVENT", "x", null,
                now.plusSeconds(3600), null, null, null, null, null, null, 0, now, now);
        when(store.find(id)).thenReturn(Optional.of(other));
        assertThrows(ak.dev.nibras.app.common.exception.ResourceNotFoundException.class, () -> svc.get(conv, id, member));
    }

    // ── answers ─────────────────────────────────────────────────────────────

    @Test
    void answersFollowTheKind() {
        UUID ev = UUID.randomUUID(), mp = UUID.randomUUID();
        when(store.find(ev)).thenReturn(Optional.of(stored(ev, organizer, "EVENT", now.plus(Duration.ofDays(1)), 0)));
        when(store.find(mp)).thenReturn(Optional.of(stored(mp, organizer, "MEETING_POINT", null, 0)));
        svc.respond(conv, ev, member, "going");
        verify(store).rsvp(ev, member, "GOING");
        assertEquals("EVENT_RESPONSE_INVALID", assertThrows(BadRequestException.class,
                () -> svc.respond(conv, ev, member, "CONFIRMED")).getErrorCode());
        svc.respond(conv, mp, member, "CONFIRMED");
        verify(store).rsvp(mp, member, "CONFIRMED");
        assertThrows(BadRequestException.class, () -> svc.respond(conv, mp, member, "MAYBE"));
        svc.respond(conv, ev, member, "NONE");
        verify(store).clearRsvp(ev, member);
    }

    @Test
    void noAnswersAfterCancelOrEnd() {
        UUID cancelled = UUID.randomUUID(), over = UUID.randomUUID();
        when(store.find(cancelled)).thenReturn(Optional.of(new GroupEventStore.EventRow(cancelled, conv, null, organizer, "EVENT", "x", null,
                now.plusSeconds(3600), null, null, null, null, null, now, 1, now, now)));
        when(store.find(over)).thenReturn(Optional.of(stored(over, organizer, "EVENT", now.minus(Duration.ofHours(7)), 0)));
        assertEquals("EVENT_CANCELLED", assertThrows(AppException.class, () -> svc.respond(conv, cancelled, member, "GOING")).getErrorCode());
        assertEquals("EVENT_ENDED", assertThrows(AppException.class, () -> svc.respond(conv, over, member, "GOING")).getErrorCode());
    }

    @Test
    void theBroadcastNeverCarriesTheActorsOwnAnswer() {
        UUID ev = UUID.randomUUID();
        when(store.find(ev)).thenReturn(Optional.of(stored(ev, organizer, "EVENT", now.plus(Duration.ofDays(1)), 0)));
        when(store.responseOf(ev, member)).thenReturn(Optional.of("GOING"));
        GroupEventService.EventView mine = svc.respond(conv, ev, member, "GOING");
        assertEquals("GOING", mine.myResponse());
        ArgumentCaptor<ChatRealtimeEvent> evt = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster).broadcast(any(), evt.capture());
        GroupEventService.EventView sent = (GroupEventService.EventView) evt.getValue().getPayload().get("event");
        assertNull(sent.myResponse());
        assertFalse(sent.canEdit());
    }

    // ── reminders ───────────────────────────────────────────────────────────

    @Test
    void remindersGoToGoingMaybeAndTheOrganizerWhoAreStillMembers() {
        UUID id = UUID.randomUUID(), left = UUID.randomUUID();
        GroupEventStore.EventRow e = stored(id, organizer, "EVENT", now.plus(Duration.ofMinutes(30)), 0);
        when(store.dueReminders(any(), anyInt())).thenReturn(List.of(e));
        when(store.claimReminder(id)).thenReturn(true, false);
        when(store.responders(eq(id), any())).thenReturn(List.of(member, left));
        svc.sendDueReminders();
        verify(notifications).notifyNewMessage(eq(member), eq(organizer), eq(conv), anyString(), contains("Study circle"));
        verify(notifications).notifyNewMessage(eq(organizer), eq(organizer), eq(conv), anyString(), anyString());
        verify(notifications, never()).notifyNewMessage(eq(left), any(), any(), any(), any());
        svc.sendDueReminders();                                            // claimed already: nothing twice
        verify(notifications, times(2)).notifyNewMessage(any(), any(), any(), any(), any());
    }

    @Test
    void dueAtAndEnded() {
        assertNull(GroupEventService.dueAt(null, 30));
        assertNull(GroupEventService.dueAt(now, null));
        assertEquals(now.minus(Duration.ofMinutes(10)), GroupEventService.dueAt(now, 10));
        assertFalse(svc.ended(stored(UUID.randomUUID(), organizer, "MEETING_POINT", null, 0)), "a meeting point without a time never ends");
        assertTrue(svc.ended(stored(UUID.randomUUID(), organizer, "EVENT", now.minus(Duration.ofHours(7)), 0)));
        assertFalse(svc.ended(stored(UUID.randomUUID(), organizer, "EVENT", now.minus(Duration.ofHours(5)), 0)));
    }

    @Test
    void switchedOff() {
        props.getEvents().setEnabled(false);
        assertEquals("CHAT_FEATURE_DISABLED", assertThrows(AppException.class, () -> svc.list(conv, member, false, 10)).getErrorCode());
        svc.sendDueReminders();
        verifyNoInteractions(store);
    }
}
