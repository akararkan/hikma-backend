package ak.dev.nibras.app.suggestions.service;

import ak.dev.nibras.app.chat.service.PresenceService;
import ak.dev.nibras.app.settings.notification.push.PushNotifier;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Facts;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.LedgerRow;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Settings;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.Action;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.FollowGroup;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.SkipWhy;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The bundled follow_back push: docs/suggestions/BRIEF.md §6 and acceptance items 21 and 18 (follow storm). Synthetic ids only. */
class FollowBackNotifierTest {

    static final UUID ME = new UUID(0, 1);
    static final String ZONE = "Asia/Baghdad";                               // UTC+3, no daylight saving
    static final Settings ON = new Settings(true, true, true, true, false, 22, 8, ZONE);
    /** Wednesday 2026-12-23 15:00 in Baghdad: outside quiet hours. */
    static final long DAY = ZonedDateTime.of(2026, 12, 23, 15, 0, 0, 0, ZoneId.of(ZONE)).toInstant().toEpochMilli();
    /** Same day, 23:30 in Baghdad: inside 22:00 to 08:00. */
    static final long NIGHT = ZonedDateTime.of(2026, 12, 23, 23, 30, 0, 0, ZoneId.of(ZONE)).toInstant().toEpochMilli();

    static UUID id(int n) { return new UUID(7, n); }

    static Facts follower(UUID id) { return facts(id, true, false, false); }

    static Facts facts(UUID id, boolean followsMe, boolean iFollow, boolean blocked) {
        return new Facts(id, null, false, false, false, false, true, iFollow, followsMe, false, blocked, false,
                null, false, 0, 10, 0, 0, null);
    }

    @Test
    void forty_follows_in_ten_minutes_make_one_push_with_two_names() {
        Map<UUID, Long> events = new LinkedHashMap<>();
        Map<UUID, Facts> facts = new LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            events.put(id(i), DAY - 10 * 60_000L + i * 15_000L);
            facts.put(id(i), follower(id(i)));
        }
        var plan = FollowBackNotifier.plan(ME, events, facts, ON, List.of(), false, DAY);
        assertEquals(Action.SEND, plan.decision().action());
        assertEquals(2, plan.group().actors().size());
        assertEquals(38, plan.group().others());
        assertEquals(List.of(id(39).toString(), id(38).toString()), plan.group().actors());   // newest first
        assertEquals("Aso, Hana and 38 others followed you", FollowBackNotifier.sentence(plan.group(), List.of("Aso", "Hana")));
    }

    @Test
    void unfollowed_followed_back_and_blocked_people_are_left_out() {
        Map<UUID, Long> events = new LinkedHashMap<>();
        for (int i = 0; i < 4; i++) events.put(id(i), DAY - i * 1000L);
        Map<UUID, Facts> facts = Map.of(
                id(0), follower(id(0)),
                id(1), facts(id(1), false, false, false),   // unfollowed again
                id(2), facts(id(2), true, true, false),     // I followed back meanwhile
                id(3), facts(id(3), true, false, true));    // blocked
        var plan = FollowBackNotifier.plan(ME, events, facts, ON, List.of(), false, DAY);
        assertEquals(List.of(id(0).toString()), plan.group().actors());
        assertEquals(0, plan.group().others());
        assertEquals("Hana followed you", FollowBackNotifier.sentence(plan.group(), List.of("Hana")));
    }

    @Test
    void nobody_left_means_no_push() {
        var plan = FollowBackNotifier.plan(ME, Map.of(id(1), DAY), Map.of(id(1), facts(id(1), false, false, false)),
                ON, List.of(), false, DAY);
        assertEquals(Action.SKIP, plan.decision().action());
        assertNull(plan.group());
    }

    @Test
    void quiet_hours_wait_for_the_morning_on_the_phone_clock() {
        var plan = FollowBackNotifier.plan(ME, Map.of(id(1), NIGHT - 60_000L), Map.of(id(1), follower(id(1))),
                ON, List.of(), false, NIGHT);
        assertEquals(Action.DEFER, plan.decision().action());
        ZonedDateTime until = Instant.ofEpochMilli(plan.decision().untilMs()).atZone(ZoneId.of(ZONE));
        assertEquals(8, until.getHour());
        assertEquals(24, until.getDayOfMonth());
    }

    @Test
    void a_follow_too_old_by_morning_is_dropped_and_no_daily_cap_applies() {
        var old = FollowBackNotifier.plan(ME, Map.of(id(1), NIGHT - 20 * 3_600_000L), Map.of(id(1), follower(id(1))),
                ON, List.of(), false, NIGHT);
        assertEquals(SkipWhy.EXPIRED, old.decision().why());
        // five suggestion pushes today and many follow-back pushes: follow_back still goes
        var busy = FollowBackNotifier.plan(ME, Map.of(id(1), DAY), Map.of(id(1), follower(id(1))), ON,
                List.of(new LedgerRow("weekly_suggestions", 1, 1, Instant.ofEpochMilli(DAY - 3_600_000L)),
                        new LedgerRow("follow_back", 0, 300, Instant.ofEpochMilli(DAY - 60_000L))), false, DAY);
        assertEquals(Action.SEND, busy.decision().action());
    }

    @Test
    void app_open_means_no_push_and_switch_off_means_disabled() {
        var open = FollowBackNotifier.plan(ME, Map.of(id(1), DAY), Map.of(id(1), follower(id(1))), ON, List.of(), true, DAY);
        assertEquals(Action.IN_APP, open.decision().action());
        Settings off = new Settings(true, false, true, true, false, 22, 8, ZONE);
        var disabled = FollowBackNotifier.plan(ME, Map.of(id(1), DAY), Map.of(id(1), follower(id(1))), off, List.of(), false, DAY);
        assertEquals(SkipWhy.DISABLED, disabled.decision().why());
    }

    @Test
    void sentences_and_event_keys() {
        assertEquals("Aso and Hana followed you", FollowBackNotifier.sentence(new FollowGroup(List.of("a", "b"), 0), List.of("Aso", "Hana")));
        assertEquals("Aso, Hana and 1 other followed you", FollowBackNotifier.sentence(new FollowGroup(List.of("a", "b"), 1), List.of("Aso", "Hana")));
        assertEquals("Aso and 2 others followed you", FollowBackNotifier.sentence(new FollowGroup(List.of("a", "b"), 1), List.of("Aso")));
        assertEquals("3 people followed you", FollowBackNotifier.sentence(new FollowGroup(List.of("a", "b"), 1), List.of()));
        String key = FollowBackNotifier.eventKey(ME, DAY);
        assertTrue(key.length() <= 120, "event_key column is varchar(120)");
        assertNotEquals(key, FollowBackNotifier.eventKey(new UUID(0, 2), DAY), "two people never share a bundle key");
    }

    // ── takeOver: who keeps the usual push ─────────────────────────────────────────────────────────────────────

    SuggestionQueries q = mock(SuggestionQueries.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ZSetOperations<String, String> zset = mock(ZSetOperations.class);
    @SuppressWarnings("unchecked") ObjectProvider<PresenceService> presence = mock(ObjectProvider.class);
    FollowBackNotifier notifier = new FollowBackNotifier(q, mock(UserRepository.class), mock(UserProfileRepository.class),
            mock(PushNotifier.class), redis, presence);

    @Test
    void a_new_follower_i_do_not_follow_is_held_for_bundling() {
        when(q.facts(eq(ME), any())).thenReturn(Map.of(id(1), follower(id(1))));
        when(q.settings(ME)).thenReturn(ON);
        when(redis.opsForZSet()).thenReturn(zset);
        assertTrue(notifier.takeOver(ME, id(1)));
        verify(zset).add(eq(FollowBackNotifier.EVENTS + ME), eq(id(1).toString()), anyDouble());
        verify(zset).addIfAbsent(eq(FollowBackNotifier.DUE), eq(ME.toString()), anyDouble());
    }

    @Test
    void the_usual_push_stays_for_a_follow_back_or_an_unknown_time_zone() {
        when(q.facts(eq(ME), any())).thenReturn(Map.of(id(1), facts(id(1), true, true, false)));
        when(q.settings(ME)).thenReturn(ON);
        assertFalse(notifier.takeOver(ME, id(1)), "I already follow them: their follow is a follow back");
        when(q.facts(eq(ME), any())).thenReturn(Map.of(id(1), follower(id(1))));
        when(q.settings(ME)).thenReturn(new Settings(true, true, true, true, false, 22, 8, null));
        assertFalse(notifier.takeOver(ME, id(1)), "no phone time zone yet");
        verifyNoInteractions(redis);
    }

    @Test
    void switch_off_means_no_push_at_all_and_trouble_means_the_usual_push() {
        when(q.facts(eq(ME), any())).thenReturn(Map.of(id(1), follower(id(1))));
        when(q.settings(ME)).thenReturn(new Settings(true, false, true, true, false, 22, 8, null));
        assertTrue(notifier.takeOver(ME, id(1)));
        verifyNoInteractions(redis);
        when(q.facts(eq(ME), any())).thenThrow(new IllegalStateException("db down"));
        assertFalse(notifier.takeOver(ME, id(1)));
        assertFalse(notifier.takeOver(ME, ME));
    }
}
