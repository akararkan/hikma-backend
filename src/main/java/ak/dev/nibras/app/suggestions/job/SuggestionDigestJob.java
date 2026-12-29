package ak.dev.nibras.app.suggestions.job;

import ak.dev.nibras.app.chat.service.PresenceService;
import ak.dev.nibras.app.settings.notification.push.PushNotifier;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Audience;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Joined;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.Action;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.NotifDecision;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.NotifKind;
import ak.dev.nibras.app.suggestions.service.AccountSuggestionService;
import ak.dev.nibras.app.suggestions.service.FollowBackNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The three job-sent suggestion pushes (docs/suggestions/BRIEF.md §6.1), once an hour:
 * <ul>
 *   <li>{@code weekly_suggestions}: Friday, 17:00 to 20:59 on the phone's clock, "5 accounts you may like".</li>
 *   <li>{@code popular_pick}: Tuesday, same hours, one famous account from the viewer's own list. Off by default.</li>
 *   <li>{@code friend_joined}: someone who joined in the last 48 hours and whom at least 3 people the viewer follows
 *       already follow. The push does not say who.</li>
 * </ul>
 * Every send asks {@link SuggestionRules#decideNotification} first (switch, 1 a day across these kinds, cooldowns,
 * monthly caps, quiet hours, app open) and writes the ledger before the push, so a second instance or a re-run sends
 * nothing twice. A user whose phone time zone is unknown gets none of these. "Defer" and "in the app" simply wait for
 * the next hourly run while the event is still fresh. Logs carry counts only.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuggestionDigestJob {

    static final int FIRST_HOUR = 17;
    static final int LAST_HOUR = 20;
    static final int FRIEND_MIN_MUTUAL = 3;
    static final int WEEKLY_MIN_ACCOUNTS = 3;
    static final String SUGGESTIONS_HREF = "/suggestions";
    private static final int PAGE = 500;
    private static final int MAX_PAGES = 40;

    private final SuggestionQueries q;
    private final AccountSuggestionService suggestions;
    private final PushNotifier push;
    private final ObjectProvider<PresenceService> presence;

    /** "Someone you know joined" from stored phone contacts (additive 2026-12-29). Optional. */
    private ak.dev.nibras.app.signup.contacts.ContactJoinedService contactJoined;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setContactJoined(ak.dev.nibras.app.signup.contacts.ContactJoinedService contactJoined) { this.contactJoined = contactJoined; }

    @Scheduled(cron = "${nibras.suggestions.digest.cron:0 7 * * * *}", zone = "UTC")
    public void run() {
        long now = System.currentTimeMillis();
        Map<String, Integer> tally = new TreeMap<>();
        try { weekly(now, tally); } catch (Exception e) { log.warn("[SUGG] weekly run failed: {}", e.getClass().getSimpleName()); }
        try { popularPick(now, tally); } catch (Exception e) { log.warn("[SUGG] popular run failed: {}", e.getClass().getSimpleName()); }
        try { friendJoined(now, tally); } catch (Exception e) { log.warn("[SUGG] friend-joined run failed: {}", e.getClass().getSimpleName()); }
        try { contactJoined(now, tally); } catch (Exception e) { log.warn("[SUGG] contact-joined run failed: {}", e.getClass().getSimpleName()); }
        if (!tally.isEmpty()) log.info("[SUGG] suggestion pushes: {}", tally);
    }

    void weekly(long now, Map<String, Integer> tally) {
        UUID after = SuggestionQueries.ZERO;
        for (int p = 0; p < MAX_PAGES; p++) {
            List<Audience> page = q.audience(NotifKind.WEEKLY_SUGGESTIONS.key, after, PAGE);
            for (Audience a : page) {
                ZonedDateTime local = localTime(a.timeZone(), now);
                if (local == null || !inSendWindow(local, DayOfWeek.FRIDAY)) continue;
                NotifDecision d = decide(a.userId(), NotifKind.WEEKLY_SUGGESTIONS, now, sinceWindowOpened(local));
                if (d.action() != Action.SEND) { count(tally, "weekly", d); continue; }
                int n = safePeople(a.userId(), 5).size();
                if (n < WEEKLY_MIN_ACCOUNTS) { tally.merge("weekly:too_few", 1, Integer::sum); continue; }
                if (!q.record(a.userId(), NotifKind.WEEKLY_SUGGESTIONS.key, null, "wk:" + a.userId() + ":" + weekKey(local))) continue;
                push.deliverLink(a.userId(), null, NotifKind.WEEKLY_SUGGESTIONS.key, "Suggested for you",
                        n + " accounts you may like", SUGGESTIONS_HREF);
                tally.merge("weekly:sent", 1, Integer::sum);
            }
            if (page.size() < PAGE) return;
            after = page.get(page.size() - 1).userId();
        }
    }

    void popularPick(long now, Map<String, Integer> tally) {
        UUID after = SuggestionQueries.ZERO;
        for (int p = 0; p < MAX_PAGES; p++) {
            List<Audience> page = q.audience(NotifKind.POPULAR_PICK.key, after, PAGE);
            for (Audience a : page) {
                ZonedDateTime local = localTime(a.timeZone(), now);
                if (local == null || !inSendWindow(local, DayOfWeek.TUESDAY)) continue;
                NotifDecision d = decide(a.userId(), NotifKind.POPULAR_PICK, now, sinceWindowOpened(local));
                if (d.action() != Action.SEND) { count(tally, "popular", d); continue; }
                SuggestionDtos.Account pick = safePeople(a.userId(), 20).stream()
                        .filter(SuggestionDtos.Account::famous).findFirst().orElse(null);
                if (pick == null) { tally.merge("popular:none", 1, Integer::sum); continue; }
                // once per person (the unique index on user, kind, subject), once per week (the event key)
                if (!q.record(a.userId(), NotifKind.POPULAR_PICK.key, pick.id(), "pp:" + a.userId() + ":" + weekKey(local))) continue;
                push.deliverLink(a.userId(), null, NotifKind.POPULAR_PICK.key, "Popular this week",
                        pick.displayName() + " is popular on Nibras right now", focusHref(pick.id()));
                tally.merge("popular:sent", 1, Integer::sum);
            }
            if (page.size() < PAGE) return;
            after = page.get(page.size() - 1).userId();
        }
    }

    void friendJoined(long now, Map<String, Integer> tally) {
        LocalDateTime nowLocal = LocalDateTime.now();
        LocalDateTime since = nowLocal.minusSeconds(NotifKind.FRIEND_JOINED.expireAfterMs / 1000);
        UUID afterViewer = SuggestionQueries.ZERO, afterJoined = SuggestionQueries.ZERO, lastViewer = null;
        for (int p = 0; p < MAX_PAGES; p++) {
            List<Joined> page = q.friendJoined(since, nowLocal, FRIEND_MIN_MUTUAL, afterViewer, afterJoined, PAGE);
            for (Joined j : page) {
                if (j.viewer().equals(lastViewer)) continue;          // one a run per viewer (the daily cap says so anyway)
                lastViewer = j.viewer();
                long age = Math.max(0, java.time.Duration.between(j.joinedAt(), nowLocal).toMillis());
                NotifDecision d = decide(j.viewer(), NotifKind.FRIEND_JOINED, now, age);
                if (d.action() != Action.SEND) { count(tally, "friend_joined", d); continue; }
                if (!q.record(j.viewer(), NotifKind.FRIEND_JOINED.key, j.joined(), "fj:" + j.viewer() + ":" + j.joined())) continue;
                push.deliverLink(j.viewer(), null, NotifKind.FRIEND_JOINED.key, "Suggested for you",
                        "Someone you may know joined Nibras", focusHref(j.joined()));
                tally.merge("friend_joined:sent", 1, Integer::sum);
            }
            if (page.size() < PAGE) return;
            Joined last = page.get(page.size() - 1);
            afterViewer = last.viewer();
            afterJoined = last.joined();
        }
    }

    /**
     * A new account whose number is in someone's stored contacts (they asked to be told, BRIEF C9). Same decision, ledger and push as
     * {@link #friendJoined}; the event key {@code cj:} keeps the two apart and the ledger's unique index means once per pair. The push says
     * nothing about who, and nothing about contacts.
     */
    void contactJoined(long now, Map<String, Integer> tally) {
        if (contactJoined == null) return;
        LocalDateTime nowLocal = LocalDateTime.now();
        LocalDateTime since = nowLocal.minusSeconds(NotifKind.FRIEND_JOINED.expireAfterMs / 1000);
        for (var joiner : contactJoined.recentJoiners(since, 500)) {
            for (UUID viewer : contactJoined.whoToTell(joiner.id(), 200)) {
                long age = Math.max(0, java.time.Duration.between(joiner.createdAt(), nowLocal).toMillis());
                NotifDecision d = decide(viewer, NotifKind.FRIEND_JOINED, now, age);
                if (d.action() != Action.SEND) { count(tally, "contact_joined", d); continue; }
                if (!q.record(viewer, NotifKind.FRIEND_JOINED.key, joiner.id(), "cj:" + viewer + ":" + joiner.id())) continue;
                push.deliverLink(viewer, null, NotifKind.FRIEND_JOINED.key, "Suggested for you",
                        "Someone you know joined Nibras", focusHref(joiner.id()));
                tally.merge("contact_joined:sent", 1, Integer::sum);
            }
        }
    }

    // ── helpers (static ones are tested) ───────────────────────────────────────────────────────────────────────

    private NotifDecision decide(UUID user, NotifKind kind, long now, long eventAgeMs) {
        var s = q.settings(user);
        return SuggestionRules.decideNotification(kind,
                FollowBackNotifier.context(s, q.ledger(user), isOnline(user), now, eventAgeMs));
    }

    private List<SuggestionDtos.Account> safePeople(UUID user, int limit) {
        try { return suggestions.people(user, limit, null, false).items(); }
        catch (Exception e) { return List.of(); }
    }

    private boolean isOnline(UUID user) {
        try { PresenceService p = presence.getIfAvailable(); return p != null && p.isOnline(user); }
        catch (Exception e) { return false; }
    }

    private static void count(Map<String, Integer> tally, String kind, NotifDecision d) {
        tally.merge(kind + ":" + (d.why() != null ? d.why().name().toLowerCase() : d.action().name().toLowerCase()), 1, Integer::sum);
    }

    /** The phone's clock now, or null when the stored zone is missing or not a real zone. */
    static ZonedDateTime localTime(String zone, long now) {
        if (zone == null || zone.isBlank()) return null;
        try { return Instant.ofEpochMilli(now).atZone(ZoneId.of(zone)); }
        catch (Exception e) { return null; }
    }

    /** {@code day}, from 17:00 to 20:59 on the phone's clock. */
    static boolean inSendWindow(ZonedDateTime local, DayOfWeek day) {
        return local.getDayOfWeek() == day && local.getHour() >= FIRST_HOUR && local.getHour() <= LAST_HOUR;
    }

    static long sinceWindowOpened(ZonedDateTime local) {
        return java.time.Duration.between(local.withHour(FIRST_HOUR).withMinute(0).withSecond(0).withNano(0), local).toMillis();
    }

    /** ISO week of the phone's date, e.g. 2026-W52: one weekly push per week even across instances. */
    static String weekKey(ZonedDateTime local) {
        return local.get(IsoFields.WEEK_BASED_YEAR) + "-W" + local.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
    }

    /** The Suggested page with this account first. The app checks it is still eligible; if not, the normal list. */
    static String focusHref(UUID id) {
        return SUGGESTIONS_HREF + "?focus=" + id;
    }
}
