package ak.dev.nibras.app.suggestions.rules;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Who to suggest ("Suggested for you", "Popular accounts"), in what order, and when to notify — a line-for-line port
 * of {@code packages/suggestions-core/src/suggestions.ts} in nibras-mobile (docs/suggestions/BRIEF.md Appendix A).
 *
 * <p>Pure: no database, no Spring. The server fills {@link Candidate} from SQL; the apps only show the result.
 * {@code SuggestionRulesGoldenTest} reads {@code golden.json} (written by the TypeScript original) and must give the
 * same ids in the same order, the same reasons and the same notification decisions. Change a rule in BOTH places and
 * regenerate golden.json.
 *
 * <p>Logs are deliberately absent: nothing here may record who was suggested to whom.
 */
public final class SuggestionRules {

    private SuggestionRules() {}

    // ── inputs ─────────────────────────────────────────────────────────────────

    /** One account as seen from one viewer. All relationship fields are computed by the server for THIS viewer. */
    public record Candidate(
            String id,
            int mutualCount, boolean inViewerContacts, int interactions28d, boolean followsViewer, boolean sameRegion,
            int sharedInterests,
            long followerCount, int accountAgeDays, int postsLast30d, double engagementRate, boolean verified,
            boolean hasActiveStory, int reportCount30d, boolean hasAvatar,
            boolean isSelf, boolean blockedEitherWay, boolean alreadyFollowing, boolean requestPending, boolean suspended,
            boolean optedOut, boolean ageGroupMismatch, Long dismissedAtMs, boolean hiddenForever) {}

    public record Famous(long minFollowers, int minAccountAgeDays, int minPosts30d, double minEngagement) {}

    public record Policy(int dismissCooldownDays, int maxReports30d, int minAccountAgeDays, Famous famous) {}

    public static final Policy DEFAULT_POLICY = new Policy(60, 3, 1, new Famous(1000, 30, 4, 0.01));

    public record Weights(double mutual, double contact, double interaction, double followsYou, double region,
                          double interest, double interestCap, double popularity, double story) {}

    public static final Weights DEFAULT_WEIGHTS = new Weights(3, 4, 2, 2, 0.5, 0.7, 5, 0.3, 0.5);

    // ── eligibility ────────────────────────────────────────────────────────────

    public enum Ineligible {
        SELF("self"), BLOCKED("blocked"), ALREADY_FOLLOWING("already_following"), REQUEST_PENDING("request_pending"),
        SUSPENDED("suspended"), OPTED_OUT("opted_out"), AGE_GROUP("age_group"), HIDDEN_FOREVER("hidden_forever"),
        DISMISSED("dismissed"), REPORTED("reported"), TOO_NEW("too_new"), EMPTY_PROFILE("empty_profile");

        public final String key;
        Ineligible(String key) { this.key = key; }
    }

    private static final long DAY_MS = 86_400_000L;

    /**
     * The adult/minor rule (owner decision 2026-12-29): a viewer and a candidate must be in the same age group.
     * {@code users.age_group} is 'adult' or 'minor'; a missing, blank or unrecognised value is a legacy account and counts
     * as adult, so such an account is never shown to a minor and a minor is never shown to it.
     */
    public static boolean ageGroupMismatch(String viewerGroup, String candidateGroup) {
        return isMinor(viewerGroup) != isMinor(candidateGroup);
    }

    private static boolean isMinor(String g) { return g != null && "minor".equalsIgnoreCase(g.trim()); }

    /** null = may be suggested. The first matching reason wins; the order is the order of the checks below. */
    public static Ineligible ineligibleReason(Candidate c, long nowMs, Policy p) {
        if (c.isSelf()) return Ineligible.SELF;
        if (c.blockedEitherWay()) return Ineligible.BLOCKED;
        if (c.alreadyFollowing()) return Ineligible.ALREADY_FOLLOWING;
        if (c.requestPending()) return Ineligible.REQUEST_PENDING;
        if (c.suspended()) return Ineligible.SUSPENDED;
        if (c.optedOut()) return Ineligible.OPTED_OUT;
        if (c.ageGroupMismatch()) return Ineligible.AGE_GROUP;
        if (c.hiddenForever()) return Ineligible.HIDDEN_FOREVER;
        if (c.dismissedAtMs() != null && nowMs - c.dismissedAtMs() < p.dismissCooldownDays() * DAY_MS) return Ineligible.DISMISSED;
        if (c.reportCount30d() >= p.maxReports30d()) return Ineligible.REPORTED;
        if (c.accountAgeDays() < p.minAccountAgeDays()) return Ineligible.TOO_NEW;
        if (!c.hasAvatar() && c.postsLast30d() == 0 && c.followerCount() == 0) return Ineligible.EMPTY_PROFILE;
        return null;
    }

    // ── scoring ────────────────────────────────────────────────────────────────

    /** fdlibm's log (StrictMath), the same algorithm V8 uses, so scores match the TypeScript original bit for bit. */
    private static double ln1p(double x) {
        return StrictMath.log(1 + Math.max(0, Double.isFinite(x) ? x : 0));
    }

    /** "People you may know": closeness first, popularity only as a small push. */
    public static double relationScore(Candidate c, Weights w) {
        return w.mutual() * ln1p(c.mutualCount())
                + (c.inViewerContacts() ? w.contact() : 0)
                + w.interaction() * ln1p(c.interactions28d())
                + (c.followsViewer() ? w.followsYou() : 0)
                + (c.sameRegion() ? w.region() : 0)
                + w.interest() * Math.min(Math.max(0, c.sharedInterests()), w.interestCap())
                + w.popularity() * ln1p(c.followerCount())
                + (c.hasActiveStory() ? w.story() : 0);
    }

    /** Is this account "famous" enough to be shown in Popular accounts? */
    public static boolean isFamous(Candidate c, Policy p) {
        Famous f = p.famous();
        if (c.followerCount() < f.minFollowers() || c.accountAgeDays() < f.minAccountAgeDays() || c.postsLast30d() < f.minPosts30d()) return false;
        return !(c.engagementRate() < f.minEngagement());
    }

    /** Popular accounts ranking: reach (log), real engagement (capped at 20%), activity, verification. */
    public static double famousScore(Candidate c) {
        double rate = Double.isNaN(c.engagementRate()) ? 0 : c.engagementRate();
        double engagement = Math.min(Math.max(0, rate), 0.2) / 0.2;
        double activity = Math.min(Math.max(0, c.postsLast30d()), 30) / 30.0;
        return 2 * ln1p(c.followerCount()) + 8 * engagement + 2 * activity + (c.verified() ? 2 : 0) + (c.hasActiveStory() ? 0.5 : 0);
    }

    // ── reasons ────────────────────────────────────────────────────────────────

    public enum ReasonKey {
        IN_CONTACTS("in_contacts"), MUTUAL("mutual"), FOLLOWS_YOU("follows_you"), ENGAGED("engaged"),
        INTEREST("interest"), POPULAR("popular"), NEAR_YOU("near_you");

        public final String key;
        ReasonKey(String key) { this.key = key; }

        /** The wire name back to the key; null for anything unknown. */
        public static ReasonKey fromKey(String k) {
            for (ReasonKey r : values()) if (r.key.equals(k)) return r;
            return null;
        }
    }

    /** One label per card. {@code count} is set for MUTUAL only. */
    public record Reason(ReasonKey key, Integer count) {}

    /** It never says who looked at whom; "engaged" is only the viewer's own activity. */
    public static Reason reasonOf(Candidate c, boolean famous) {
        if (c.inViewerContacts()) return new Reason(ReasonKey.IN_CONTACTS, null);
        if (c.mutualCount() >= 1) return new Reason(ReasonKey.MUTUAL, c.mutualCount());
        if (c.followsViewer()) return new Reason(ReasonKey.FOLLOWS_YOU, null);
        if (c.interactions28d() >= 1) return new Reason(ReasonKey.ENGAGED, null);
        if (c.sharedInterests() >= 1) return new Reason(ReasonKey.INTEREST, null);
        if (famous) return new Reason(ReasonKey.POPULAR, null);
        return new Reason(ReasonKey.NEAR_YOU, null);
    }

    // ── building the list ──────────────────────────────────────────────────────

    public record Suggestion(String id, double score, Reason reason, boolean famous, boolean hasActiveStory) {}

    public record BuildOptions(int limit, int famousEvery, int maxPerReason, long nowMs, Policy policy, Weights weights) {
        public BuildOptions(int limit, int famousEvery, int maxPerReason, long nowMs) {
            this(limit, famousEvery, maxPerReason, nowMs, DEFAULT_POLICY, DEFAULT_WEIGHTS);
        }
    }

    /** Highest score first; ties by id (UTF-16 order, as JavaScript's {@code <}), so refreshes give the same order. */
    private static final Comparator<Suggestion> ORDER = (a, b) -> {
        int byScore = Double.compare(b.score(), a.score());
        return byScore != 0 ? byScore : a.id().compareTo(b.id());
    };

    /**
     * Builds the list shown to one viewer: drop the ineligible, rank people by relationScore and famous accounts by
     * famousScore, put a famous account in every {@code famousEvery}-th slot when one is left, show each account
     * once, and let no more than {@code maxPerReason} cards share a reason.
     */
    public static List<Suggestion> buildSuggestions(List<Candidate> cands, BuildOptions o) {
        Policy p = o.policy() != null ? o.policy() : DEFAULT_POLICY;
        Weights w = o.weights() != null ? o.weights() : DEFAULT_WEIGHTS;
        List<Candidate> ok = cands.stream().filter(c -> ineligibleReason(c, o.nowMs(), p) == null).toList();

        List<Suggestion> people = new ArrayList<>();
        List<Suggestion> famous = new ArrayList<>();
        for (Candidate c : ok) {
            boolean isFam = isFamous(c, p);
            if (c.mutualCount() > 0 || c.inViewerContacts() || c.interactions28d() > 0 || c.followsViewer()
                    || c.sharedInterests() > 0 || c.sameRegion()) {
                people.add(new Suggestion(c.id(), relationScore(c, w), reasonOf(c, isFam), isFam, c.hasActiveStory()));
            }
            if (isFam) famous.add(new Suggestion(c.id(), famousScore(c), reasonOf(c, true), true, c.hasActiveStory()));
        }
        people.sort(ORDER);
        famous.sort(ORDER);

        List<Suggestion> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<ReasonKey, Integer> perReason = new EnumMap<>(ReasonKey.class);
        int[] pi = { 0 };
        int[] fi = { 0 };
        while (out.size() < o.limit()) {
            int slot = out.size() + 1;
            boolean wantFamous = o.famousEvery() > 0 && slot % o.famousEvery() == 0;
            char[] order = wantFamous ? new char[] { 'f', 'p' } : new char[] { 'p', 'f' };
            boolean placed = false;
            for (char k : order) {
                Suggestion s = k == 'f' ? next(famous, fi, seen, perReason, o.maxPerReason())
                                        : next(people, pi, seen, perReason, o.maxPerReason());
                if (s != null) {
                    seen.add(s.id());
                    perReason.merge(s.reason().key(), 1, Integer::sum);
                    out.add(s);
                    placed = true;
                    break;
                }
            }
            if (!placed) break;
        }
        return out;
    }

    /** The next usable entry from {@code list} starting at {@code cursor[0]}; advances the cursor past what it read. */
    private static Suggestion next(List<Suggestion> list, int[] cursor, Set<String> seen, Map<ReasonKey, Integer> perReason, int maxPerReason) {
        while (cursor[0] < list.size()) {
            Suggestion s = list.get(cursor[0]++);
            if (!seen.contains(s.id()) && perReason.getOrDefault(s.reason().key(), 0) < maxPerReason) return s;
        }
        return null;
    }

    // ── notifications ──────────────────────────────────────────────────────────

    public enum NotifKind {
        FOLLOW_BACK("follow_back", 0L, Long.MAX_VALUE, 24 * 3_600_000L),
        FRIEND_JOINED("friend_joined", 6 * 3_600_000L, 8, 48 * 3_600_000L),
        WEEKLY_SUGGESTIONS("weekly_suggestions", (long) (6.5 * DAY_MS), 5, 24 * 3_600_000L),
        POPULAR_PICK("popular_pick", 14 * DAY_MS, 2, 24 * 3_600_000L);

        public final String key;
        public final long cooldownMs;
        public final long maxPerMonth;
        public final long expireAfterMs;

        NotifKind(String key, long cooldownMs, long maxPerMonth, long expireAfterMs) {
            this.key = key; this.cooldownMs = cooldownMs; this.maxPerMonth = maxPerMonth; this.expireAfterMs = expireAfterMs;
        }

        public static NotifKind fromKey(String key) {
            for (NotifKind k : values()) if (k.key.equals(key)) return k;
            throw new IllegalArgumentException("unknown notification kind");
        }
    }

    /** NOTIF_RULES.maxSuggestionPushesPerDay: every kind except follow_back shares this daily cap. */
    public static final int MAX_SUGGESTION_PUSHES_PER_DAY = 1;

    public record NotifContext(long nowMs, int tzOffsetMinutes, int quietStartHour, int quietEndHour,
                               Map<NotifKind, Boolean> enabled, boolean appOpenNow, int sentLast24h,
                               Map<NotifKind, Long> lastSentMs, Map<NotifKind, Integer> sentThisMonth, long eventAgeMs) {}

    public enum Action { SEND, DEFER, IN_APP, SKIP }

    public enum SkipWhy { DISABLED, CAP, COOLDOWN, EXPIRED }

    /** {@code untilMs} is set for DEFER, {@code why} for SKIP. */
    public record NotifDecision(Action action, Long untilMs, SkipWhy why) {
        static NotifDecision send() { return new NotifDecision(Action.SEND, null, null); }
        static NotifDecision inApp() { return new NotifDecision(Action.IN_APP, null, null); }
        static NotifDecision defer(long until) { return new NotifDecision(Action.DEFER, until, null); }
        static NotifDecision skip(SkipWhy why) { return new NotifDecision(Action.SKIP, null, why); }
    }

    /** Is {@code nowMs} inside quiet hours for this user? Handles windows that cross midnight (22 to 8). */
    public static boolean inQuietHours(long nowMs, int tzOffsetMinutes, int startHour, int endHour) {
        if (startHour == endHour) return false;
        double local = Math.floorMod(Math.floorDiv(nowMs, 60_000L) + tzOffsetMinutes, 1440L) / 60.0;
        return startHour < endHour ? local >= startHour && local < endHour : local >= startHour || local < endHour;
    }

    /** The next moment when quiet hours end (strictly after nowMs), as UTC milliseconds. */
    public static long quietEndsAt(long nowMs, int tzOffsetMinutes, int endHour) {
        long minute = Math.floorDiv(nowMs, 60_000L);
        long localMin = Math.floorMod(minute + tzOffsetMinutes, 1440L);
        long delta = Math.floorMod(endHour * 60L - localMin + 1440L, 1440L);
        if (delta == 0) delta = 1440;
        return (minute + delta) * 60_000L;
    }

    public static NotifDecision decideNotification(NotifKind kind, NotifContext c) {
        if (!Boolean.TRUE.equals(c.enabled().get(kind))) return NotifDecision.skip(SkipWhy.DISABLED);
        if (c.eventAgeMs() > kind.expireAfterMs) return NotifDecision.skip(SkipWhy.EXPIRED);
        if (kind != NotifKind.FOLLOW_BACK && c.sentLast24h() >= MAX_SUGGESTION_PUSHES_PER_DAY) return NotifDecision.skip(SkipWhy.CAP);
        if (c.sentThisMonth().getOrDefault(kind, 0) >= kind.maxPerMonth) return NotifDecision.skip(SkipWhy.CAP);
        Long last = c.lastSentMs().get(kind);
        if (last != null && c.nowMs() - last < kind.cooldownMs) return NotifDecision.skip(SkipWhy.COOLDOWN);
        if (c.appOpenNow()) return NotifDecision.inApp();
        if (inQuietHours(c.nowMs(), c.tzOffsetMinutes(), c.quietStartHour(), c.quietEndHour())) {
            long until = quietEndsAt(c.nowMs(), c.tzOffsetMinutes(), c.quietEndHour());
            // do not defer past the point where the event is too old to matter
            return until - c.nowMs() + c.eventAgeMs() > kind.expireAfterMs ? NotifDecision.skip(SkipWhy.EXPIRED) : NotifDecision.defer(until);
        }
        return NotifDecision.send();
    }

    // ── bundling follow notifications ──────────────────────────────────────────

    public record FollowEvent(String actorId, long atMs) {}

    public record FollowGroup(List<String> actors, int others) {}

    /** "Aso, Hana and 3 others followed you": events within {@code windowMs} of the newest are bundled; each actor once. */
    public static FollowGroup groupFollowEvents(List<FollowEvent> events, long windowMs, int nameLimit) {
        if (events.isEmpty()) return null;
        long newest = events.stream().mapToLong(FollowEvent::atMs).max().orElseThrow();
        List<FollowEvent> inWin = new ArrayList<>(events.stream().filter(e -> newest - e.atMs() <= windowMs).toList());
        inWin.sort((a, b) -> a.atMs() != b.atMs() ? Long.compare(b.atMs(), a.atMs()) : a.actorId().compareTo(b.actorId()));
        LinkedHashSet<String> uniq = new LinkedHashSet<>();
        for (FollowEvent e : inWin) uniq.add(e.actorId());
        int n = Math.max(1, nameLimit);
        List<String> all = new ArrayList<>(uniq);
        return new FollowGroup(List.copyOf(all.subList(0, Math.min(n, all.size()))), Math.max(0, all.size() - n));
    }

    public static FollowGroup groupFollowEvents(List<FollowEvent> events, long windowMs) {
        return groupFollowEvents(events, windowMs, 2);
    }
}
