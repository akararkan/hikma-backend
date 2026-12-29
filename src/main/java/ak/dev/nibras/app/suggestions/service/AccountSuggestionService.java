package ak.dev.nibras.app.suggestions.service;

import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.UserAuthorAffinityEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.UserAuthorAffinityRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.suggestions.api.SuggestionDtos;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries;
import ak.dev.nibras.app.suggestions.data.SuggestionQueries.Facts;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.BuildOptions;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.Candidate;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.ReasonKey;
import ak.dev.nibras.app.suggestions.rules.SuggestionRules.Suggestion;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import ak.dev.nibras.app.user.service.VerifiedLookup;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Suggested accounts (docs/suggestions/BRIEF.md §5, §7). The SERVER ranks: candidates from friends of friends, people
 * who follow the viewer, the viewer's own interactions, shared tags and Popular, then {@link SuggestionRules} (the
 * tested port of suggestions.ts) decides who is eligible, the score, the one reason and the mix.
 *
 * <p>The ranked list is kept per viewer for 6 hours, and every page is checked again against fresh facts before it
 * goes out: a block, a follow, a request, a dismissal, an opt-out or a suspension takes effect on the very next
 * request even though the list is cached. The list itself is not thrown away on those changes, so a page cursor
 * (an index into it) never skips or repeats anyone.</p>
 *
 * <p>Logs carry counts only: never who was suggested to whom.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountSuggestionService {

    static final int RANKED_MAX = 60;
    static final int PAGE_MAX = 30;
    static final Duration CACHE_TTL = Duration.ofHours(6);
    static final String CACHE_PREFIX = "sugg:people:v1:";

    private final SuggestionQueries q;
    private final UserRepository userRepo;
    private final UserProfileRepository profileRepo;
    private final VerifiedLookup verifiedLookup;
    private final StoryByAuthorRepository storyRepo;
    private final CassandraStoryService storyService;
    private final UserAuthorAffinityRepository affinityRepo;
    private final StringRedisTemplate redis;
    private final RateLimiter rateLimiter;

    /** People already in the viewer's stored contacts (additive 2026-12-29). Optional: without it the reason "in your contacts" never shows. */
    private ak.dev.nibras.app.signup.contacts.ContactCandidateSource contactSource;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setContactSource(ak.dev.nibras.app.signup.contacts.ContactCandidateSource contactSource) { this.contactSource = contactSource; }

    // ── People you may know ────────────────────────────────────────────────────────────────────────────────────

    public SuggestionDtos.Page people(UUID viewer, int limit, String cursor, boolean refresh) {
        limitRate(viewer);
        int n = clamp(limit);
        int from = Math.max(0, parseIndex(cursor));
        if (refresh && from == 0) evict(viewer);
        List<Ranked> ranked = rankedFor(viewer);
        List<SuggestionDtos.Account> out = new ArrayList<>(n);
        int i = from;
        while (i < ranked.size() && out.size() < n) {
            List<Ranked> window = ranked.subList(i, Math.min(ranked.size(), i + (n - out.size()) * 2));
            out.addAll(fresh(viewer, window));
            i += window.size();
            if (out.size() > n) out = new ArrayList<>(out.subList(0, n));
        }
        // An index into the cached list, just after the last card actually returned: cards looked at but cut off
        // by the page size come first on the next page, so nothing is skipped and nothing repeats.
        int after = out.isEmpty() ? i : indexAfter(ranked, out, from);
        String next = after < ranked.size() ? String.valueOf(after) : null;
        return new SuggestionDtos.Page(out, next);
    }

    /** Popular accounts, biggest first, keyset on (followers, id). */
    public SuggestionDtos.Page popular(UUID viewer, int limit, String cursor) {
        limitRate(viewer);
        int n = clamp(limit);
        String[] c = parsePair(cursor);
        Integer curCount = c == null ? null : Integer.valueOf(c[0]);
        UUID curId = c == null ? null : UUID.fromString(c[1]);
        List<SuggestionQueries.Counted> rows = q.popular(viewer, curCount, curId, n);
        List<Ranked> ranked = rows.stream().map(r -> new Ranked(r.id(), ReasonKey.POPULAR, null, true)).toList();
        List<SuggestionDtos.Account> out = fresh(viewer, ranked);
        String next = rows.size() < n ? null : pair(String.valueOf(rows.getLast().count()), rows.getLast().id().toString());
        return new SuggestionDtos.Page(out, next);
    }

    /** People who follow the viewer and whom the viewer does not follow. Newest first, keyset. */
    public SuggestionDtos.Page followBack(UUID viewer, int limit, String cursor) {
        limitRate(viewer);
        int n = clamp(limit);
        String[] c = parsePair(cursor);
        LocalDateTime curAt = c == null ? null : LocalDateTime.parse(c[0]);
        UUID curId = c == null ? null : UUID.fromString(c[1]);
        List<SuggestionQueries.Dated> rows = q.followBack(viewer, curAt, curId, n);
        List<Ranked> ranked = rows.stream().map(r -> new Ranked(r.id(), ReasonKey.FOLLOWS_YOU, null, false)).toList();
        Map<UUID, Facts> facts = q.facts(viewer, withViewer(viewer, ids(ranked)));
        Facts meFacts = facts.get(viewer);
        // Follow back is about people who already follow you: only blocks, suspension and an existing follow or
        // request take a row away here, not the suggestion-only rules (dismissed, opted out, too new).
        List<Ranked> keep = ranked.stream().filter(r -> {
            Facts f = facts.get(r.id());
            return f != null && meFacts != null && !SuggestionRules.ageGroupMismatch(meFacts.ageGroup(), f.ageGroup())
                    && !f.blocked() && !f.restricted() && !f.suspended() && !f.locked() && !f.following() && !f.requested();
        }).toList();
        List<SuggestionDtos.Account> out = hydrate(viewer, keep, facts);
        String next = rows.size() < n ? null : pair(rows.getLast().at().toString(), rows.getLast().id().toString());
        return new SuggestionDtos.Page(out, next);
    }

    // ── Dismiss, Undo, clear ───────────────────────────────────────────────────────────────────────────────────

    public void dismiss(UUID viewer, UUID candidate, boolean forever) {
        if (viewer.equals(candidate)) throw new BadRequestException("You cannot dismiss yourself.");
        q.dismiss(viewer, candidate, forever);
    }

    public void undoDismiss(UUID viewer, UUID candidate) { q.undoDismiss(viewer, candidate); }

    public int clearDismissals(UUID viewer) {
        int n = q.clearDismissals(viewer);
        evict(viewer);
        return n;
    }

    // ── Settings ───────────────────────────────────────────────────────────────────────────────────────────────

    public SuggestionDtos.Settings settings(UUID viewer) { return dto(q.settings(viewer)); }

    public SuggestionDtos.Settings updateSettings(UUID viewer, SuggestionDtos.SettingsPatch p) {
        SuggestionQueries.Settings cur = q.settings(viewer);
        int qs = p.quietStartHour() == null ? cur.quietStart() : hour(p.quietStartHour());
        int qe = p.quietEndHour() == null ? cur.quietEnd() : hour(p.quietEndHour());
        String tz = cur.timeZone();
        if (p.timeZone() != null) {
            String t = p.timeZone().trim();
            if (t.isEmpty()) tz = null;
            else {
                try { tz = ZoneId.of(t).getId(); }
                catch (Exception e) { throw new BadRequestException("Unknown time zone."); }
            }
        }
        SuggestionQueries.Settings next = new SuggestionQueries.Settings(
                or(p.suggestMe(), cur.suggestMe()), or(p.followBack(), cur.followBack()),
                or(p.friendJoined(), cur.friendJoined()), or(p.weeklySuggestions(), cur.weekly()),
                or(p.popularPick(), cur.popularPick()), qs, qe, tz);
        q.saveSettings(viewer, next);
        return dto(next);
    }

    // ── ranking ────────────────────────────────────────────────────────────────────────────────────────────────

    /** One entry of the cached list. */
    record Ranked(UUID id, ReasonKey reason, Integer count, boolean famous) {}

    List<Ranked> rankedFor(UUID viewer) {
        String key = CACHE_PREFIX + viewer;
        try {
            String hit = redis.opsForValue().get(key);
            if (hit != null) return decode(hit);
        } catch (Exception e) {
            log.debug("[SUGGEST] cache read skipped: {}", e.getClass().getSimpleName());
        }
        List<Ranked> ranked = rank(viewer, Instant.now());
        try { redis.opsForValue().set(key, encode(ranked), CACHE_TTL); }
        catch (Exception e) { log.debug("[SUGGEST] cache write skipped: {}", e.getClass().getSimpleName()); }
        return ranked;
    }

    List<Ranked> rank(UUID viewer, Instant now) {
        Map<UUID, Long> mutual = toMap(q.friendsOfFriends(viewer, 300));
        Set<UUID> fans = q.followBack(viewer, null, null, 100).stream().map(SuggestionQueries.Dated::id)
                .collect(Collectors.toSet());
        Map<UUID, Long> interests = toMap(q.sharedInterests(viewer, 100));
        Map<UUID, Long> engaged = engaged(viewer);
        Set<UUID> inContacts = contactSource == null ? Set.of() : contactSource.candidates(viewer, 60);
        List<SuggestionQueries.Counted> popular = q.popular(viewer, null, null, 40);

        Set<UUID> ids = new LinkedHashSet<>();
        ids.addAll(inContacts); ids.addAll(mutual.keySet()); ids.addAll(fans); ids.addAll(engaged.keySet()); ids.addAll(interests.keySet());
        popular.forEach(p -> ids.add(p.id()));
        ids.remove(viewer);
        if (ids.isEmpty()) return List.of();

        Map<UUID, Facts> facts = new HashMap<>();
        for (List<UUID> chunk : chunks(new ArrayList<>(ids), 200)) facts.putAll(q.facts(viewer, chunk));
        Facts me = q.facts(viewer, List.of(viewer)).get(viewer);
        String myPlace = me == null ? null : blankToNull(me.location());
        String myAge = me == null ? null : me.ageGroup();
        Set<UUID> verified = verifiedLookup.verifiedAmong(facts.keySet());
        Map<UUID, Instant> stories = storiesFor(viewer, facts.values().stream()
                .filter(f -> !f.isPrivate()).map(Facts::id).toList(), now);

        List<Candidate> cands = new ArrayList<>(facts.size());
        for (Facts f : facts.values()) {
            // No facts for the viewer (cannot check the age group): nobody is suggested.
            if (me == null) break;
            cands.add(candidate(viewer, f, now, myAge,
                    mutual.getOrDefault(f.id(), 0L).intValue(),
                    (int) Math.min(Integer.MAX_VALUE, engaged.getOrDefault(f.id(), 0L)),
                    fans.contains(f.id()) || f.followsViewer(),
                    myPlace != null && myPlace.equals(blankToNull(f.location())),
                    interests.getOrDefault(f.id(), 0L).intValue(),
                    verified.contains(f.id()), stories.containsKey(f.id()), inContacts.contains(f.id()), false));
        }
        List<Suggestion> built = SuggestionRules.buildSuggestions(cands, new BuildOptions(RANKED_MAX, 4, 6, now.toEpochMilli()));
        log.debug("[SUGGEST] ranked {} of {} candidates", built.size(), cands.size());
        return built.stream().map(s -> new Ranked(UUID.fromString(s.id()), s.reason().key(), s.reason().count(), s.famous())).toList();
    }

    /**
     * {@code newcomerOk}: someone from the viewer's own phone contacts who just joined is exactly who should be shown, so the
     * "too new" and "empty profile" rules (meant for strangers) do not apply to them. Every safety rule still does.
     */
    static Candidate candidate(UUID viewer, Facts f, Instant now, String viewerAge, int mutual, int interactions, boolean followsViewer,
                               boolean sameRegion, int sharedInterests, boolean verified, boolean story, boolean inContacts, boolean newcomerOk) {
        int ageDays = newcomerOk ? 3650 : f.createdAt() == null ? 0
                : (int) Math.max(0, ChronoUnit.DAYS.between(f.createdAt(), LocalDateTime.ofInstant(now, ZoneId.systemDefault())));
        return new Candidate(f.id().toString(), mutual, inContacts, interactions, followsViewer, sameRegion, sharedInterests,
                f.followers(), ageDays, f.posts30d(), f.engagementRate(), verified, story, f.reports30d(), newcomerOk || f.hasAvatar(),
                viewer.equals(f.id()), f.blocked() || f.restricted(), f.following(), f.requested(),
                f.suspended() || f.locked(), f.optedOut(),
                SuggestionRules.ageGroupMismatch(viewerAge, f.ageGroup()),
                f.forever() || f.dismissedAt() == null ? null : f.dismissedAt().toEpochMilli(), f.forever());
    }

    /**
     * The safety pass for one page: fresh facts for these accounts, the rules' eligibility again, then names,
     * avatars and story rings. Anyone who stopped being eligible since the list was cached is simply left out.
     */
    /** Cards for people matched from the viewer's contacts: the same safety pass as every page, with the reason "in your contacts". */
    public List<SuggestionDtos.Account> contactCards(UUID viewer, List<UUID> ids) {
        return fresh(viewer, ids.stream().map(id -> new Ranked(id, ReasonKey.IN_CONTACTS, null, false)).toList(), new HashSet<>(ids));
    }

    /** Cards for the follow step: the same safety pass, any reason line (the step shows its own heading). */
    public List<SuggestionDtos.Account> starterCards(UUID viewer, List<UUID> ids, Set<UUID> fromContacts) {
        return fresh(viewer, ids.stream().map(id -> new Ranked(id, fromContacts.contains(id) ? ReasonKey.IN_CONTACTS : ReasonKey.POPULAR, null, false)).toList(),
                fromContacts);
    }

    /** The most followed eligible accounts right now. Not checked for age group here: callers show them through {@link #starterCards} (the safety pass), which does. */
    public List<UUID> popularIds(UUID viewer, int n) {
        return q.popular(viewer, null, null, n).stream().map(SuggestionQueries.Counted::id).toList();
    }

    List<SuggestionDtos.Account> fresh(UUID viewer, List<Ranked> page) { return fresh(viewer, page, Set.of()); }

    List<SuggestionDtos.Account> fresh(UUID viewer, List<Ranked> page, Set<UUID> newcomerOk) {
        if (page.isEmpty()) return List.of();
        Map<UUID, Facts> facts = q.facts(viewer, withViewer(viewer, ids(page)));
        Facts meFacts = facts.get(viewer);
        if (meFacts == null) return List.of();            // the viewer's own age group cannot be read: show nobody
        Instant now = Instant.now();
        List<Ranked> keep = page.stream().filter(r -> {
            Facts f = facts.get(r.id());
            if (f == null) return false;
            Candidate c = candidate(viewer, f, now, meFacts.ageGroup(), 0, 0, false, false, 0, false, false, false, newcomerOk.contains(r.id()));
            return SuggestionRules.ineligibleReason(c, now.toEpochMilli(), SuggestionRules.DEFAULT_POLICY) == null;
        }).toList();
        return hydrate(viewer, keep, facts);
    }

    List<SuggestionDtos.Account> hydrate(UUID viewer, List<Ranked> page, Map<UUID, Facts> facts) {
        if (page.isEmpty()) return List.of();
        List<UUID> ids = ids(page);
        Map<UUID, User> users = userRepo.findActiveByIdIn(ids).stream().collect(Collectors.toMap(User::getId, Function.identity(), (a, b) -> a));
        Map<UUID, UserProfile> profiles = profileRepo.findAllByUserIdIn(ids).stream()
                .collect(Collectors.toMap(p -> p.getUser().getId(), Function.identity(), (a, b) -> a));
        Set<UUID> verified = verifiedLookup.verifiedAmong(ids);
        Instant now = Instant.now();
        Map<UUID, Instant> stories = storiesFor(viewer, page.stream()
                .filter(r -> facts.get(r.id()) != null && !facts.get(r.id()).isPrivate()).map(Ranked::id).toList(), now);
        List<SuggestionDtos.Account> out = new ArrayList<>(page.size());
        for (Ranked r : page) {
            User u = users.get(r.id());
            Facts f = facts.get(r.id());
            if (u == null || f == null) continue;
            UserProfile p = profiles.get(r.id());
            Instant storyAt = f.isPrivate() ? null : stories.get(r.id());
            out.add(new SuggestionDtos.Account(u.getId(), u.getUsername(), displayName(u, p), avatar(p),
                    verified.contains(u.getId()), f.isPrivate(),
                    new SuggestionDtos.Reason(r.reason().key, r.reason() == ReasonKey.MUTUAL ? r.count() : null),
                    r.famous(), storyAt != null, storyAt,
                    f.following() ? "FOLLOWING" : f.requested() ? "REQUESTED" : "NONE"));
        }
        return out;
    }

    /**
     * Newest active story frame per author, counting only stories THIS viewer may watch (the story service's own
     * rule: moderation, private account, hidden-from, audience). Any failure means no ring, never a wrong one.
     */
    Map<UUID, Instant> storiesFor(UUID viewer, Collection<UUID> authors, Instant now) {
        Map<UUID, Instant> out = new HashMap<>();
        if (authors.isEmpty()) return out;
        for (List<UUID> chunk : chunks(new ArrayList<>(authors), 20)) {
            try {
                for (StoryByAuthorEntity s : storyRepo.activeStoriesForAuthors(chunk)) {
                    if (s.getAuthorId() == null || s.getCreatedAt() == null) continue;
                    if (s.getExpiresAt() != null && !s.getExpiresAt().isAfter(now)) continue;
                    if (!storyService.canView(s, viewer)) continue;
                    out.merge(s.getAuthorId(), s.getCreatedAt(), (a, b) -> a.isAfter(b) ? a : b);
                }
            } catch (Exception e) {
                log.debug("[SUGGEST] story lookup skipped: {}", e.getClass().getSimpleName());
            }
        }
        return out;
    }

    private Map<UUID, Long> engaged(UUID viewer) {
        Map<UUID, Long> out = new HashMap<>();
        try {
            for (UserAuthorAffinityEntity row : affinityRepo.findAllForUser(viewer, 200)) {
                if (row.getAuthorId() != null && row.getInteractions() != null && row.getInteractions() > 0) {
                    out.put(row.getAuthorId(), row.getInteractions());
                }
            }
        } catch (Exception e) {
            log.debug("[SUGGEST] interaction source skipped: {}", e.getClass().getSimpleName());
        }
        return out;
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────────────────────────

    void evict(UUID viewer) {
        try { redis.delete(CACHE_PREFIX + viewer); } catch (Exception e) { log.debug("[SUGGEST] cache evict skipped"); }
    }

    private void limitRate(UUID viewer) { rateLimiter.check("suggestions-list", viewer, 30, Duration.ofMinutes(1)); }

    static String encode(List<Ranked> ranked) {
        StringBuilder b = new StringBuilder();
        for (Ranked r : ranked) {
            b.append(r.id()).append(',').append(r.reason().key).append(',')
             .append(r.count() == null ? "" : r.count()).append(',').append(r.famous() ? '1' : '0').append('\n');
        }
        return b.toString();
    }

    static List<Ranked> decode(String s) {
        List<Ranked> out = new ArrayList<>();
        for (String line : s.split("\n")) {
            if (line.isBlank()) continue;
            String[] p = line.split(",", -1);
            if (p.length != 4) continue;
            ReasonKey k = ReasonKey.fromKey(p[1]);
            if (k == null) continue;
            out.add(new Ranked(UUID.fromString(p[0]), k, p[2].isEmpty() ? null : Integer.valueOf(p[2]), "1".equals(p[3])));
        }
        return out;
    }

    /** The next cursor: the cached-list index just after the last card returned (or after the window, if none). */
    private static int indexAfter(List<Ranked> ranked, List<SuggestionDtos.Account> out, int from) {
        if (out.isEmpty()) return ranked.size();
        UUID last = out.getLast().id();
        for (int i = from; i < ranked.size(); i++) if (ranked.get(i).id().equals(last)) return i + 1;
        return ranked.size();
    }

    static int parseIndex(String cursor) {
        if (cursor == null || cursor.isBlank()) return 0;
        try { return Integer.parseInt(cursor.trim()); }
        catch (NumberFormatException e) { throw new BadRequestException("Bad cursor."); }
    }

    static String pair(String a, String b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((a + "|" + b).getBytes(StandardCharsets.UTF_8));
    }

    static String[] parsePair(String cursor) {
        if (cursor == null || cursor.isBlank()) return null;
        try {
            String[] p = new String(Base64.getUrlDecoder().decode(cursor.trim()), StandardCharsets.UTF_8).split("\\|", 2);
            if (p.length != 2) throw new IllegalArgumentException();
            UUID.fromString(p[1]);
            return p;
        } catch (Exception e) {
            throw new BadRequestException("Bad cursor.");
        }
    }

    private static int clamp(int limit) { return Math.max(1, Math.min(PAGE_MAX, limit <= 0 ? 20 : limit)); }

    private static int hour(int h) {
        if (h < 0 || h > 23) throw new BadRequestException("Hours go from 0 to 23.");
        return h;
    }

    private static boolean or(Boolean v, boolean fallback) { return v == null ? fallback : v; }

    private static SuggestionDtos.Settings dto(SuggestionQueries.Settings s) {
        return new SuggestionDtos.Settings(s.suggestMe(), s.followBack(), s.friendJoined(), s.weekly(), s.popularPick(),
                s.quietStart(), s.quietEnd(), s.timeZone());
    }

    private static List<UUID> withViewer(UUID viewer, List<UUID> ids) {
        List<UUID> all = new ArrayList<>(ids.size() + 1);
        all.addAll(ids);
        if (!all.contains(viewer)) all.add(viewer);
        return all;
    }

    private static List<UUID> ids(List<Ranked> rs) { return rs.stream().map(Ranked::id).toList(); }

    private static Map<UUID, Long> toMap(List<SuggestionQueries.Counted> rows) {
        Map<UUID, Long> m = new HashMap<>();
        for (SuggestionQueries.Counted r : rows) m.put(r.id(), r.count());
        return m;
    }

    private static <T> List<List<T>> chunks(List<T> list, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i += size) out.add(list.subList(i, Math.min(list.size(), i + size)));
        return out;
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }

    /** The name people see: profile display name, else first and last name, else the username. */
    static String displayName(User u, UserProfile p) {
        if (p != null && p.getDisplayName() != null && !p.getDisplayName().isBlank()) return p.getDisplayName();
        String n = (Objects.toString(u.getFname(), "") + " " + Objects.toString(u.getLname(), "")).trim();
        return n.isEmpty() ? u.getUsername() : n;
    }

    private static String avatar(UserProfile p) {
        if (p == null) return null;
        return p.getAvatarThumbUrl() != null && !p.getAvatarThumbUrl().isBlank() ? p.getAvatarThumbUrl() : p.getAvatarUrl();
    }
}
