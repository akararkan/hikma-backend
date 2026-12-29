package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.Candidate.Category;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.HashSet;

/**
 * Re-ranking (spec §6.7, §16, §3.7 guardrails): turns a score-sorted pool into the
 * page the viewer actually sees. It is a greedy slot-filler that enforces, in order:
 *
 * <ol>
 *   <li><b>one story per post per feed session</b> — already-delivered posts are skipped;</li>
 *   <li><b>social slot budget</b> — friend-activity stories take at most
 *       {@code slotBudget} of the slots (rolling over the whole session) and never more
 *       than {@code maxConsecutive} in a row; an overflowing story that is independently
 *       relevant is demoted to an ordinary post instead of being thrown away;</li>
 *   <li><b>actor cap</b> — one actor headlines at most {@code actorHeadlineCap} stories
 *       per session;</li>
 *   <li><b>author run</b> — no author holds more than {@code maxAuthorRun} slots in a row;</li>
 *   <li><b>soft composition targets</b> — a category that is under its target share gets
 *       pulled up (deficit-driven), and repeated topics / formats within the last five
 *       slots are penalised. These are soft: if a category has no candidates, discovery
 *       fills naturally.</li>
 * </ol>
 *
 * Pure: state comes in through {@link SessionState}, the result comes out as a list plus the
 * updated state. Nothing here touches Redis or the database.
 */
public final class FeedComposer {

    private FeedComposer() { }

    /** Mutable per-feed-session counters — persisted in Redis between pages. */
    public static final class SessionState {
        public final Set<UUID> deliveredPosts = new HashSet<>();
        public final Map<UUID, Integer> actorHeadlines = new HashMap<>();
        public final EnumMap<Category, Integer> categoryCounts = new EnumMap<>(Category.class);
        public int delivered;
        public int friendStories;
        /** Trailing run of friend stories at the end of the previous page. */
        public int friendRun;
        public UUID lastAuthor;
        public int authorRun;
        public int sinceReelsUnit;
        public final LinkedList<Integer> recentTopics = new LinkedList<>();
        public final LinkedList<String> recentFormats = new LinkedList<>();

        public int count(Category c) { return categoryCounts.getOrDefault(c, 0); }

        /** Deep copy — used to dry-run a page without committing it to the session. */
        public SessionState copy() {
            SessionState c = new SessionState();
            c.deliveredPosts.addAll(deliveredPosts);
            c.actorHeadlines.putAll(actorHeadlines);
            c.categoryCounts.putAll(categoryCounts);
            c.delivered = delivered; c.friendStories = friendStories; c.friendRun = friendRun;
            c.lastAuthor = lastAuthor; c.authorRun = authorRun; c.sinceReelsUnit = sinceReelsUnit;
            c.recentTopics.addAll(recentTopics); c.recentFormats.addAll(recentFormats);
            return c;
        }
    }

    public record Result(List<Candidate> items, List<Candidate> demoted, List<Candidate> dropped) { }

    /** FOR_YOU keeps friend activity inside its slot budget; FRIENDS is entirely friend activity, so it does not. */
    public enum Mode { FOR_YOU, FRIENDS }

    public static Result compose(List<Candidate> sortedByScoreDesc, int pageSize,
                                 SessionState st, FeedProperties props) {
        return compose(sortedByScoreDesc, pageSize, st, props, Mode.FOR_YOU);
    }

    public static Result compose(List<Candidate> sortedByScoreDesc, int pageSize,
                                 SessionState st, FeedProperties props, Mode mode) {
        FeedProperties.Social sp = props.getSocial();
        FeedProperties.Mix mix = props.getMix();

        LinkedList<Candidate> pool = new LinkedList<>();
        Set<UUID> poolPosts = new HashSet<>();
        for (Candidate c : sortedByScoreDesc) {
            if (c == null || c.postId() == null) continue;
            if (st.deliveredPosts.contains(c.postId())) continue;   // one story per post per session
            if (poolPosts.add(c.postId())) pool.add(c);              // …and once per page
        }

        List<Candidate> out = new ArrayList<>(pageSize);
        List<Candidate> demoted = new ArrayList<>();
        List<Candidate> dropped = new ArrayList<>();
        Map<Category, Long> available = new EnumMap<>(Category.class);
        for (Candidate c : pool) available.merge(c.category(), 1L, Long::sum);
        double targetSum = targetSum(mix, available.keySet());
        // The soft targets pull in score units: a category that is under its share is lifted by up to
        // gain × deficit × (the pool's score spread), so a target can actually change the ordering instead of
        // being a rounding error next to the scores themselves.
        double hi = Double.NEGATIVE_INFINITY, lo = Double.POSITIVE_INFINITY;
        for (Candidate c : pool) { hi = Math.max(hi, c.score()); lo = Math.min(lo, c.score()); }
        double spread = pool.isEmpty() ? 1.0 : Math.max(1e-6, hi - lo);

        while (out.size() < pageSize && !pool.isEmpty()) {
            Candidate best = null;
            double bestAdj = Double.NEGATIVE_INFINITY;
            boolean bestDemote = false;
            Candidate bestDemoted = null;

            for (Candidate c : pool) {
                Candidate use = c;
                boolean demote = false;

                if (c.isFriendStory()) {
                    boolean blocked = blockedFriend(c, out, st, sp, mode);
                    if (blocked) {
                        if (!c.independentlyRelevant()) continue;   // cannot stand alone → wait / drop
                        use = c.demoted();                          // ordinary post, friend header removed
                        demote = true;
                    }
                }

                // author run
                UUID lastAuthor = out.isEmpty() ? st.lastAuthor : out.get(out.size() - 1).authorId();
                if (use.authorId() != null && use.authorId().equals(lastAuthor)
                        && authorRun(out, st) >= mix.getMaxAuthorRun()) {
                    continue;
                }

                double adj = adjusted(use, out, st, mix, targetSum, available.keySet(), spread);
                if (adj > bestAdj) {
                    bestAdj = adj; best = c; bestDemote = demote; bestDemoted = use;
                }
            }

            if (best == null) {
                // Every remaining candidate violates a hard run rule — relax ONLY the author run
                // (it shapes, it never drops) and take the best of what is left.
                Candidate fallback = null;
                for (Candidate c : pool) {
                    if (c.isFriendStory() && !c.independentlyRelevant() && blockedFriend(c, out, st, sp, mode)) continue;
                    fallback = c;
                    break;
                }
                if (fallback == null) { dropped.addAll(pool); break; }
                best = fallback;
                bestDemote = fallback.isFriendStory() && blockedFriend(fallback, out, st, sp, mode);
                bestDemoted = bestDemote ? fallback.demoted() : fallback;
            }

            pool.remove(best);
            Candidate chosen = bestDemoted;
            if (bestDemote) demoted.add(chosen);
            out.add(chosen);
        }
        dropped.addAll(pool);

        // fold the page into the session state
        for (Candidate c : out) record(c, st);
        return new Result(out, demoted, dropped);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static boolean blockedFriend(Candidate c, List<Candidate> out, SessionState st,
                                         FeedProperties.Social sp, Mode mode) {
        boolean forYou = mode == Mode.FOR_YOU;
        if (forYou) {
            // slot budget — rolling over the whole session
            int total = st.delivered + out.size();
            int friendSoFar = st.friendStories + countFriend(out);
            if (friendSoFar + 1 > Math.ceil(sp.getSlotBudget() * (total + 1))) return true;
            // consecutive cap (the run carries across the page boundary)
            if (trailingFriendRun(out, st) >= sp.getMaxConsecutive()) return true;
        }
        // actor cap: one very active friend must not take over the feed (looser where everything is friend activity)
        int cap = forYou ? sp.getActorHeadlineCap() : sp.getActorHeadlineCap() * 3;
        for (UUID a : c.headlineActors()) {
            if (st.actorHeadlines.getOrDefault(a, 0) + countActor(out, a) >= cap) return true;
        }
        return false;
    }

    private static double adjusted(Candidate c, List<Candidate> out, SessionState st,
                                   FeedProperties.Mix mix, double targetSum, Set<Category> available, double spread) {
        double adj = c.score();

        // soft composition target: pull a category that is under its share
        double target = targetOf(mix, c.category()) / Math.max(1e-9, targetSum);
        int total = Math.max(1, st.delivered + out.size());
        int have = st.count(c.category()) + (int) out.stream().filter(o -> o.category() == c.category()).count();
        double deficit = target - (double) have / total;
        adj += mix.getDeficitGain() * deficit * spread;

        // soft repetition penalties over the last five slots
        int topicRepeats = 0, formatRepeats = 0;
        List<Integer> topics = lastTopics(out, st, 5);
        List<String> formats = lastFormats(out, st, 5);
        if (c.topicId() != null) for (Integer t : topics) if (c.topicId().equals(t)) topicRepeats++;
        if (c.format() != null) for (String f : formats) if (c.format().equals(f)) formatRepeats++;
        adj -= (mix.getTopicRepeatPenalty() * topicRepeats + mix.getFormatRepeatPenalty() * formatRepeats) * spread;
        return adj;
    }

    private static double targetOf(FeedProperties.Mix m, Category c) {
        return switch (c) {
            case FOLLOWED -> m.getFollowed();
            case FRIEND -> m.getFriend();
            case INTEREST -> m.getInterest();
            case REELS_UNIT -> m.getReelsUnit();
            case FRESH -> m.getFresh();
            case TRENDING -> m.getTrending();
        };
    }

    private static double targetSum(FeedProperties.Mix m, Set<Category> available) {
        double s = 0;
        for (Category c : Category.values()) if (available.contains(c)) s += targetOf(m, c);
        return s <= 0 ? 1 : s;
    }

    private static int countFriend(List<Candidate> out) {
        int n = 0;
        for (Candidate c : out) if (c.isFriendStory()) n++;
        return n;
    }

    private static int countActor(List<Candidate> out, UUID actor) {
        int n = 0;
        for (Candidate c : out) if (c.isFriendStory() && c.headlineActors().contains(actor)) n++;
        return n;
    }

    private static int trailingFriendRun(List<Candidate> out, SessionState st) {
        int run = 0;
        for (int i = out.size() - 1; i >= 0 && out.get(i).isFriendStory(); i--) run++;
        if (run == out.size()) run += st.friendRun;   // the run continues across the page boundary
        return run;
    }

    private static int authorRun(List<Candidate> out, SessionState st) {
        if (out.isEmpty()) return st.authorRun;
        UUID last = out.get(out.size() - 1).authorId();
        int run = 0;
        for (int i = out.size() - 1; i >= 0 && Objects.equals(out.get(i).authorId(), last); i--) run++;
        if (run == out.size() && Objects.equals(st.lastAuthor, last)) run += st.authorRun;
        return run;
    }

    private static List<Integer> lastTopics(List<Candidate> out, SessionState st, int n) {
        List<Integer> r = new ArrayList<>(n);
        for (int i = out.size() - 1; i >= 0 && r.size() < n; i--) r.add(out.get(i).topicId());
        for (int i = st.recentTopics.size() - 1; i >= 0 && r.size() < n; i--) r.add(st.recentTopics.get(i));
        return r;
    }

    private static List<String> lastFormats(List<Candidate> out, SessionState st, int n) {
        List<String> r = new ArrayList<>(n);
        for (int i = out.size() - 1; i >= 0 && r.size() < n; i--) r.add(out.get(i).format());
        for (int i = st.recentFormats.size() - 1; i >= 0 && r.size() < n; i--) r.add(st.recentFormats.get(i));
        return r;
    }

    private static void record(Candidate c, SessionState st) {
        st.deliveredPosts.add(c.postId());
        st.delivered++;
        st.categoryCounts.merge(c.category(), 1, Integer::sum);
        if (c.isFriendStory()) {
            st.friendStories++;
            st.friendRun++;
            for (UUID a : c.headlineActors()) st.actorHeadlines.merge(a, 1, Integer::sum);
        } else {
            st.friendRun = 0;
        }
        if (Objects.equals(st.lastAuthor, c.authorId())) st.authorRun++;
        else { st.lastAuthor = c.authorId(); st.authorRun = 1; }
        st.recentTopics.addLast(c.topicId());
        st.recentFormats.addLast(c.format());
        while (st.recentTopics.size() > 8) st.recentTopics.removeFirst();
        while (st.recentFormats.size() > 8) st.recentFormats.removeFirst();
        if (c.category() == Category.REELS_UNIT) st.sinceReelsUnit = 0; else st.sinceReelsUnit++;
    }
}
