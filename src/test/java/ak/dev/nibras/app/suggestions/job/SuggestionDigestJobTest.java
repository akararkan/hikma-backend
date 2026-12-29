package ak.dev.nibras.app.suggestions.job;

import ak.dev.nibras.app.chat.service.PresenceService;
import ak.dev.nibras.app.settings.notification.push.PushNotifier;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Audience;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Joined;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.LedgerRow;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Settings;
import ak.dev.nibras.app.suggestions.service.AccountSuggestionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** weekly_suggestions, popular_pick and friend_joined (docs/suggestions/BRIEF.md §6.1). Synthetic ids only. */
class SuggestionDigestJobTest {

    static final String ZONE = "Asia/Baghdad";
    static final UUID ME = new UUID(0, 1);
    /** Friday 2026-12-25 18:10 in Baghdad. */
    static final long FRIDAY_EVENING = ZonedDateTime.of(2026, 12, 25, 18, 10, 0, 0, ZoneId.of(ZONE)).toInstant().toEpochMilli();
    static final Settings ON = new Settings(true, true, true, true, true, 22, 8, ZONE);

    SuggestionQueries q = mock(SuggestionQueries.class);
    AccountSuggestionService suggestions = mock(AccountSuggestionService.class);
    PushNotifier push = mock(PushNotifier.class);
    @SuppressWarnings("unchecked") ObjectProvider<PresenceService> presence = mock(ObjectProvider.class);
    SuggestionDigestJob job = new SuggestionDigestJob(q, suggestions, push, presence);

    static SuggestionDtos.Account account(int n, boolean famous) {
        return new SuggestionDtos.Account(new UUID(9, n), "user" + n, "Person " + n, null, false, false,
                new SuggestionDtos.Reason("mutual", 3), famous, false, null, "NONE");
    }

    static SuggestionDtos.Page page(int n) {
        List<SuggestionDtos.Account> items = new ArrayList<>();
        for (int i = 0; i < n; i++) items.add(account(i, false));
        return new SuggestionDtos.Page(items, null);
    }

    @Test
    void the_send_window_is_friday_evening_on_the_phone_clock() {
        ZonedDateTime fri17 = ZonedDateTime.of(2026, 12, 25, 17, 0, 0, 0, ZoneId.of(ZONE));
        assertTrue(SuggestionDigestJob.inSendWindow(fri17, DayOfWeek.FRIDAY));
        assertTrue(SuggestionDigestJob.inSendWindow(fri17.withHour(20).withMinute(59), DayOfWeek.FRIDAY));
        assertFalse(SuggestionDigestJob.inSendWindow(fri17.minusMinutes(1), DayOfWeek.FRIDAY));
        assertFalse(SuggestionDigestJob.inSendWindow(fri17.withHour(21), DayOfWeek.FRIDAY));
        assertFalse(SuggestionDigestJob.inSendWindow(fri17.minusDays(1), DayOfWeek.FRIDAY));
        assertNull(SuggestionDigestJob.localTime("Not/AZone", FRIDAY_EVENING));
        assertNull(SuggestionDigestJob.localTime(null, FRIDAY_EVENING));
        // 2027-01-01 is a Friday in ISO week 53 of 2026
        assertEquals("2026-W53", SuggestionDigestJob.weekKey(ZonedDateTime.of(2027, 1, 1, 18, 0, 0, 0, ZoneId.of(ZONE))));
        assertEquals("2026-W52", SuggestionDigestJob.weekKey(ZonedDateTime.of(2026, 12, 25, 18, 0, 0, 0, ZoneId.of(ZONE))));
    }

    @Test
    void weekly_sends_once_with_the_count_and_records_first() {
        when(q.audience(eq("weekly_suggestions"), any(), anyInt())).thenReturn(List.of(new Audience(ME, ZONE, 22, 8)));
        when(q.settings(ME)).thenReturn(ON);
        when(q.ledger(ME)).thenReturn(List.of());
        when(suggestions.people(ME, 5, null, false)).thenReturn(page(5));
        when(q.record(eq(ME), eq("weekly_suggestions"), isNull(), eq("wk:" + ME + ":2026-W52"))).thenReturn(true);
        Map<String, Integer> tally = new TreeMap<>();
        job.weekly(FRIDAY_EVENING, tally);
        verify(push).deliverLink(ME, null, "weekly_suggestions", "Suggested for you", "5 accounts you may like", "/suggestions");
        assertEquals(1, tally.get("weekly:sent"));
    }

    @Test
    void weekly_respects_the_shared_daily_cap_a_thin_list_and_a_repeat() {
        when(q.audience(eq("weekly_suggestions"), any(), anyInt())).thenReturn(List.of(new Audience(ME, ZONE, 22, 8)));
        when(q.settings(ME)).thenReturn(ON);
        when(q.ledger(ME)).thenReturn(List.of(new LedgerRow("friend_joined", 1, 1, Instant.ofEpochMilli(FRIDAY_EVENING - 3_600_000L))));
        job.weekly(FRIDAY_EVENING, new TreeMap<>());
        when(q.ledger(ME)).thenReturn(List.of());
        when(suggestions.people(ME, 5, null, false)).thenReturn(page(2));
        job.weekly(FRIDAY_EVENING, new TreeMap<>());
        when(suggestions.people(ME, 5, null, false)).thenReturn(page(5));
        when(q.record(any(), any(), any(), any())).thenReturn(false);              // this week's row already exists
        job.weekly(FRIDAY_EVENING, new TreeMap<>());
        job.weekly(FRIDAY_EVENING + 4 * 3_600_000L, new TreeMap<>());              // 22:10: outside the window
        verifyNoInteractions(push);
    }

    @Test
    void friend_joined_never_names_the_person_and_sends_one_per_viewer() {
        UUID a = new UUID(9, 1), b = new UUID(9, 2);
        LocalDateTime joined = LocalDateTime.now().minusHours(3);
        when(q.friendJoined(any(), any(), eq(3), any(), any(), anyInt()))
                .thenReturn(List.of(new Joined(ME, a, joined, 4), new Joined(ME, b, joined, 3)));
        when(q.settings(ME)).thenReturn(ON);
        when(q.ledger(ME)).thenReturn(List.of());
        when(q.record(eq(ME), eq("friend_joined"), eq(a), any())).thenReturn(true);
        long noonBaghdad = ZonedDateTime.now(ZoneId.of(ZONE)).withHour(12).toInstant().toEpochMilli();
        job.friendJoined(noonBaghdad, new TreeMap<>());
        verify(push, times(1)).deliverLink(ME, null, "friend_joined", "Suggested for you",
                "Someone you may know joined Nibras", "/suggestions?focus=" + a);
        verify(q, never()).record(eq(ME), eq("friend_joined"), eq(b), any());
    }

    @Test
    void popular_pick_needs_a_famous_account_in_the_viewers_own_list() {
        long tuesdayEvening = ZonedDateTime.of(2026, 12, 29, 17, 30, 0, 0, ZoneId.of(ZONE)).toInstant().toEpochMilli();
        when(q.audience(eq("popular_pick"), any(), anyInt())).thenReturn(List.of(new Audience(ME, ZONE, 22, 8)));
        when(q.settings(ME)).thenReturn(ON);
        when(q.ledger(ME)).thenReturn(List.of());
        when(suggestions.people(ME, 20, null, false)).thenReturn(page(6));
        job.popularPick(tuesdayEvening, new TreeMap<>());
        verifyNoInteractions(push);
        SuggestionDtos.Account star = account(7, true);
        when(suggestions.people(ME, 20, null, false)).thenReturn(new SuggestionDtos.Page(List.of(account(1, false), star), null));
        when(q.record(eq(ME), eq("popular_pick"), eq(star.id()), any())).thenReturn(true);
        job.popularPick(tuesdayEvening, new TreeMap<>());
        verify(push).deliverLink(eq(ME), isNull(), eq("popular_pick"), eq("Popular this week"),
                eq("Person 7 is popular on Nibras right now"), eq("/suggestions?focus=" + star.id()));
    }
}
