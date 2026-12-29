package ak.dev.nibras.app.suggestions.service;

import ak.dev.nibras.app.chat.service.PresenceService;
import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.settings.notification.push.PushNotifier;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Facts;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.LedgerRow;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Settings;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.Action;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.FollowEvent;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.FollowGroup;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.NotifContext;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.NotifDecision;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.NotifKind;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The {@code follow_back} push (docs/suggestions/BRIEF.md §6): "Hana followed you" / "Aso, Hana and 3 others followed
 * you". Someone you do not follow follows you: the inbox row is written as before, one per follower, and the PUSH is
 * held here for 10 minutes so a burst of follows becomes one push. No daily cap; quiet hours hold it until morning
 * unless it would be older than 24 hours by then.
 *
 * <p>The phone's time zone is needed for quiet hours. Until the app has sent it, {@link #takeOver} says no and the
 * existing follower push runs unchanged. A follow back of someone you already follow also keeps the existing push.</p>
 *
 * <p>Redis holds only ids and times: {@code sugg:fb:ev:<target>} (follower → time) and {@code sugg:fb:due}
 * (target → when to send). Logs carry counts only, never who followed whom.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FollowBackNotifier {

    static final long WINDOW_MS = 10 * 60_000L;
    static final String DUE = "sugg:fb:due";
    static final String EVENTS = "sugg:fb:ev:";
    static final String FOLLOWERS_HREF = "/users/me/followers";

    private final SuggestionQueries q;
    private final UserRepository userRepo;
    private final UserProfileRepository profileRepo;
    private final PushNotifier push;
    private final StringRedisTemplate redis;
    private final ObjectProvider<PresenceService> presence;

    /**
     * Called once the new follower's inbox row exists. True means this class owns the push (sent bundled, or not at
     * all because the switch is off); false means the caller sends its usual push. Never throws.
     */
    public boolean takeOver(UUID target, UUID actor) {
        if (target == null || actor == null || target.equals(actor)) return false;
        try {
            Facts f = q.facts(target, List.of(actor)).get(actor);
            if (f == null || f.following()) return false;            // a follow back of someone you follow: the usual push
            Settings s = q.settings(target);
            if (!s.followBack()) return true;                         // switched off: no push; the inbox row stays
            if (zoneOf(s) == null) return false;                      // no phone time zone yet: the usual push
            long now = System.currentTimeMillis();
            String key = EVENTS + target;
            redis.opsForZSet().add(key, actor.toString(), now);
            redis.expire(key, Duration.ofHours(25));
            redis.opsForZSet().addIfAbsent(DUE, target.toString(), now + WINDOW_MS);
            return true;
        } catch (Exception e) {
            log.debug("[SUGG] follow-back hand-off skipped: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    /** Sends every bundle whose 10 minutes are up. One instance wins each bundle (the ZREM is the claim). */
    @Scheduled(fixedDelayString = "${nibras.suggestions.follow-back.poll-ms:30000}", initialDelay = 30_000)
    public void flushDue() {
        long now = System.currentTimeMillis();
        Set<String> due;
        try { due = redis.opsForZSet().rangeByScore(DUE, 0, now, 0, 200); }
        catch (Exception e) { log.debug("[SUGG] follow-back poll skipped: {}", e.getClass().getSimpleName()); return; }
        if (due == null || due.isEmpty()) return;
        Map<Action, Integer> tally = new EnumMap<>(Action.class);
        for (String t : due) {
            Long claimed = redis.opsForZSet().remove(DUE, t);
            if (claimed == null || claimed == 0) continue;
            try { tally.merge(flush(UUID.fromString(t), now), 1, Integer::sum); }
            catch (Exception e) { log.debug("[SUGG] follow-back bundle failed: {}", e.getClass().getSimpleName()); }
        }
        if (!tally.isEmpty()) log.info("[SUGG] follow-back bundles: {}", tally);
    }

    Action flush(UUID target, long now) {
        String key = EVENTS + target;
        Set<TypedTuple<String>> raw = redis.opsForZSet().rangeWithScores(key, 0, -1);
        if (raw == null || raw.isEmpty()) return Action.SKIP;
        Map<UUID, Long> events = new LinkedHashMap<>();
        for (TypedTuple<String> t : raw) {
            if (t.getValue() == null || t.getScore() == null) continue;
            events.put(UUID.fromString(t.getValue()), t.getScore().longValue());
        }
        Settings s = q.settings(target);
        Map<UUID, Facts> facts = q.facts(target, events.keySet());
        boolean appOpen = isOnline(target);
        Plan plan = plan(target, events, facts, s, q.ledger(target), appOpen, now);
        Object[] read = raw.stream().map(TypedTuple::getValue).toArray();
        switch (plan.decision().action()) {
            case DEFER -> {                                            // the followers stay; later ones join the bundle
                redis.opsForZSet().add(DUE, target.toString(), plan.decision().untilMs());
                return Action.DEFER;
            }
            case SEND -> {
                redis.opsForZSet().remove(key, read);
                if (!q.record(target, NotifKind.FOLLOW_BACK.key, null, plan.eventKey())) return Action.SKIP;  // already sent
                String body = sentence(plan.group(), names(plan.group().actors()));
                push.deliverLink(target, NotificationKind.NEW_FOLLOWER, "follow_back",
                        plan.group().others() == 0 && plan.group().actors().size() == 1 ? "New follower" : "New followers",
                        body, FOLLOWERS_HREF);
                return Action.SEND;
            }
            default -> {                                               // in the app now, switched off, expired: no push
                redis.opsForZSet().remove(key, read);
                return plan.decision().action();
            }
        }
    }

    // ── the pure part (tested without Redis or a database) ─────────────────────────────────────────────────────

    /** {@code group} is null when nobody is left to tell about. */
    record Plan(NotifDecision decision, FollowGroup group, String eventKey) {}

    /**
     * Who is still worth telling about (still follows you, you have not followed back, no block or restriction either
     * way, not suspended), bundled with {@link SuggestionRules#groupFollowEvents}, and what the rules say to do.
     */
    static Plan plan(UUID target, Map<UUID, Long> events, Map<UUID, Facts> facts, Settings s, List<LedgerRow> ledger,
                     boolean appOpen, long now) {
        List<FollowEvent> keep = new ArrayList<>();
        for (Map.Entry<UUID, Long> e : events.entrySet()) {
            Facts f = facts.get(e.getKey());
            if (f == null || !f.followsViewer() || f.following() || f.blocked() || f.restricted() || f.suspended() || f.locked()) continue;
            keep.add(new FollowEvent(e.getKey().toString(), e.getValue()));
        }
        if (keep.isEmpty()) {                                          // everyone unfollowed, was followed back or blocked
            return new Plan(new NotifDecision(Action.SKIP, null, SuggestionRules.SkipWhy.EXPIRED), null, null);
        }
        FollowGroup g = SuggestionRules.groupFollowEvents(keep, NotifKind.FOLLOW_BACK.expireAfterMs);
        long newest = keep.stream().mapToLong(FollowEvent::atMs).max().orElse(now);
        long oldest = keep.stream().mapToLong(FollowEvent::atMs).min().orElse(now);
        NotifDecision d = SuggestionRules.decideNotification(NotifKind.FOLLOW_BACK, context(s, ledger, appOpen, now, now - newest));
        return new Plan(d, g, eventKey(target, oldest));
    }

    /** The rules' view of one user: switches, quiet hours in the phone's zone, and what the ledger says was sent. */
    public static NotifContext context(Settings s, List<LedgerRow> ledger, boolean appOpen, long now, long eventAgeMs) {
        Map<NotifKind, Boolean> enabled = new EnumMap<>(NotifKind.class);
        enabled.put(NotifKind.FOLLOW_BACK, s.followBack());
        enabled.put(NotifKind.FRIEND_JOINED, s.friendJoined());
        enabled.put(NotifKind.WEEKLY_SUGGESTIONS, s.weekly());
        enabled.put(NotifKind.POPULAR_PICK, s.popularPick());
        Map<NotifKind, Long> last = new HashMap<>();
        Map<NotifKind, Integer> month = new HashMap<>();
        int day = 0;
        for (LedgerRow r : ledger) {
            NotifKind k;
            try { k = NotifKind.fromKey(r.kind()); } catch (IllegalArgumentException e) { continue; }
            if (r.lastSent() != null) last.put(k, r.lastSent().toEpochMilli());
            month.put(k, r.last30d());
            day += r.last24h();
        }
        ZoneId zone = zoneOf(s);
        int offset = zone == null ? 0 : zone.getRules().getOffset(Instant.ofEpochMilli(now)).getTotalSeconds() / 60;
        return new NotifContext(now, offset, s.quietStart(), s.quietEnd(), enabled, appOpen, day, last, month, eventAgeMs);
    }

    /** One bundle, one ledger row: the event_key index makes a second send of the same bundle a no-op (≤ 120 chars). */
    static String eventKey(UUID target, long oldestMs) {
        return "fb:" + target + ":" + oldestMs;
    }

    /** "Hana followed you", "Aso and Hana followed you", "Aso, Hana and 3 others followed you". */
    static String sentence(FollowGroup g, List<String> names) {
        int others = g.others() + Math.max(0, g.actors().size() - names.size());   // a name that could not be read counts as "other"
        if (names.isEmpty()) return others == 1 ? "1 person followed you" : others + " people followed you";
        if (others == 0) return names.size() == 1 ? names.get(0) + " followed you" : names.get(0) + " and " + names.get(1) + " followed you";
        String who = names.size() == 1 ? names.get(0) : names.get(0) + ", " + names.get(1);
        return who + " and " + others + (others == 1 ? " other followed you" : " others followed you");
    }

    public static ZoneId zoneOf(Settings s) {
        if (s == null || s.timeZone() == null || s.timeZone().isBlank()) return null;
        try { return ZoneId.of(s.timeZone()); } catch (Exception e) { return null; }
    }

    private List<String> names(List<String> ids) {
        List<UUID> uuids = ids.stream().map(UUID::fromString).toList();
        Map<UUID, User> users = new HashMap<>();
        for (User u : userRepo.findActiveByIdIn(uuids)) users.put(u.getId(), u);
        Map<UUID, UserProfile> profiles = new HashMap<>();
        for (UserProfile p : profileRepo.findAllByUserIdIn(uuids)) profiles.put(p.getUser().getId(), p);
        List<String> out = new ArrayList<>();
        for (UUID id : uuids) {
            User u = users.get(id);
            if (u != null) out.add(AccountSuggestionService.displayName(u, profiles.get(id)));
        }
        return out;
    }

    private boolean isOnline(UUID user) {
        try {
            PresenceService p = presence.getIfAvailable();
            return p != null && p.isOnline(user);
        } catch (Exception e) {
            return false;
        }
    }
}
