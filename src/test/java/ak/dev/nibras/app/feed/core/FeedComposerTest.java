package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.Candidate.Category;
import ak.dev.nibras.app.feed.core.FeedComposer.SessionState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Acceptance tests #11, #12, #14 and the §16 diversity rules. */
class FeedComposerTest {

    private final FeedProperties props = new FeedProperties();
    private final Instant t = Instant.parse("2026-12-19T10:00:00Z");

    private Candidate original(double score, UUID author) {
        return new Candidate(UUID.randomUUID(), author, 1, "TEXT", Category.FOLLOWED, StoryType.ORIGINAL,
                List.of(), score, score, true, t);
    }

    private Candidate friend(double score, UUID author, UUID actor, boolean independent) {
        return new Candidate(UUID.randomUUID(), author, 2, "TEXT", Category.FRIEND, StoryType.FRIEND_LIKED,
                List.of(actor), score, score * 0.5, independent, t);
    }

    private List<Candidate> sorted(List<Candidate> in) {
        List<Candidate> l = new ArrayList<>(in);
        l.sort(Comparator.comparingDouble(Candidate::score).reversed());
        return l;
    }

    @Test @DisplayName("#12 friend stories stay within the slot budget and never more than 2 in a row")
    void slotBudgetAndRun() {
        List<Candidate> pool = new ArrayList<>();
        // 30 friend stories that all outscore the 30 ordinary posts
        for (int i = 0; i < 30; i++) pool.add(friend(10 + i, UUID.randomUUID(), UUID.randomUUID(), true));
        for (int i = 0; i < 30; i++) pool.add(original(1 + i * 0.01, UUID.randomUUID()));

        SessionState st = new SessionState();
        var res = FeedComposer.compose(sorted(pool), 20, st, props);
        List<Candidate> page = res.items();
        assertThat(page).hasSize(20);

        long friendStories = page.stream().filter(Candidate::isFriendStory).count();
        assertThat(friendStories).isLessThanOrEqualTo((long) Math.ceil(0.25 * 20));
        int run = 0, maxRun = 0;
        for (Candidate c : page) { run = c.isFriendStory() ? run + 1 : 0; maxRun = Math.max(maxRun, run); }
        assertThat(maxRun).isLessThanOrEqualTo(2);
    }

    @Test @DisplayName("an over-budget friend story that stands on its own is demoted to an ordinary post, not discarded")
    void overflowIsDemoted() {
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 12; i++) pool.add(friend(50 + i, UUID.randomUUID(), UUID.randomUUID(), true));
        SessionState st = new SessionState();
        var res = FeedComposer.compose(sorted(pool), 10, st, props);
        assertThat(res.items()).hasSize(10);                                // nothing was lost
        assertThat(res.demoted()).isNotEmpty();
        assertThat(res.demoted()).allMatch(c -> c.storyType() == StoryType.RECOMMENDED);
        assertThat(res.items().stream().filter(Candidate::isFriendStory).count()).isLessThanOrEqualTo(3);
    }

    @Test @DisplayName("#13 an over-budget friend story that cannot stand alone (spam a friend liked) is dropped")
    void spamDropped() {
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 6; i++) pool.add(friend(50 + i, UUID.randomUUID(), UUID.randomUUID(), false));
        for (int i = 0; i < 6; i++) pool.add(original(1, UUID.randomUUID()));
        SessionState st = new SessionState();
        var res = FeedComposer.compose(sorted(pool), 12, st, props);
        long friends = res.items().stream().filter(Candidate::isFriendStory).count();
        assertThat(friends).isLessThanOrEqualTo(3);
        assertThat(res.items().stream().filter(c -> c.storyType() == StoryType.RECOMMENDED)).isEmpty();
        assertThat(res.dropped()).isNotEmpty();
    }

    @Test @DisplayName("#11 one friend headlines at most 2 stories per feed session, across pages")
    void actorCap() {
        UUID busy = UUID.randomUUID();
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 10; i++) pool.add(friend(90 + i, UUID.randomUUID(), busy, true));
        for (int i = 0; i < 40; i++) pool.add(original(1, UUID.randomUUID()));

        SessionState st = new SessionState();
        List<Candidate> shown = new ArrayList<>();
        shown.addAll(FeedComposer.compose(sorted(pool), 20, st, props).items());
        shown.addAll(FeedComposer.compose(sorted(pool), 20, st, props).items());   // second page, same session
        long headlinedByBusy = shown.stream().filter(c -> c.isFriendStory() && c.headlineActors().contains(busy)).count();
        assertThat(headlinedByBusy).isLessThanOrEqualTo(2);
    }

    @Test @DisplayName("#14 a post that appears in two sources is delivered once per session")
    void dedupe() {
        UUID postId = UUID.randomUUID();
        Candidate a = new Candidate(postId, UUID.randomUUID(), 1, "TEXT", Category.FOLLOWED, StoryType.ORIGINAL,
                List.of(), 5, 5, true, t);
        Candidate b = new Candidate(postId, UUID.randomUUID(), 1, "TEXT", Category.INTEREST, StoryType.RECOMMENDED,
                List.of(), 4, 4, true, t);
        SessionState st = new SessionState();
        assertThat(FeedComposer.compose(sorted(List.of(a, b)), 10, st, props).items()).hasSize(1);
        // …and not again on the next page of the same session
        assertThat(FeedComposer.compose(sorted(List.of(a, b)), 10, st, props).items()).isEmpty();
    }

    @Test @DisplayName("§16 no author holds more than 2 consecutive slots when other authors exist")
    void authorRun() {
        UUID prolific = UUID.randomUUID();
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 8; i++) pool.add(original(100 - i, prolific));
        for (int i = 0; i < 8; i++) pool.add(original(1 + i * 0.01, UUID.randomUUID()));
        List<Candidate> page = FeedComposer.compose(sorted(pool), 12, new SessionState(), props).items();
        int run = 0, maxRun = 0;
        UUID prev = null;
        for (Candidate c : page) {
            run = c.authorId().equals(prev) ? run + 1 : 1;
            prev = c.authorId();
            maxRun = Math.max(maxRun, run);
        }
        assertThat(maxRun).isLessThanOrEqualTo(2);
    }

    @Test @DisplayName("§16 a single-author feed still renders (the cap shapes, it never drops)")
    void singleAuthorStillFills() {
        UUID only = UUID.randomUUID();
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 6; i++) pool.add(original(10 - i, only));
        assertThat(FeedComposer.compose(sorted(pool), 6, new SessionState(), props).items()).hasSize(6);
    }

    @Test @DisplayName("§16 soft targets: with abundant candidates every category shows up, not just the top scorer")
    void softCompositionTargets() {
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 40; i++) pool.add(original(5.0 - i * 0.01, UUID.randomUUID()));
        for (int i = 0; i < 20; i++) pool.add(new Candidate(UUID.randomUUID(), UUID.randomUUID(), 3, "IMAGE",
                Category.INTEREST, StoryType.RECOMMENDED, List.of(), 4.8 - i * 0.01, 4.8, true, t));
        for (int i = 0; i < 10; i++) pool.add(new Candidate(UUID.randomUUID(), UUID.randomUUID(), 4, "TEXT",
                Category.TRENDING, StoryType.TRENDING, List.of(), 4.0 - i * 0.01, 4.0, true, t));
        Map<Category, Integer> n = new HashMap<>();
        for (Candidate c : FeedComposer.compose(sorted(pool), 20, new SessionState(), props).items())
            n.merge(c.category(), 1, Integer::sum);
        assertThat(n.getOrDefault(Category.INTEREST, 0)).isGreaterThan(0);
        assertThat(n.getOrDefault(Category.FOLLOWED, 0)).isGreaterThan(n.getOrDefault(Category.INTEREST, 0));
    }

    @Test @DisplayName("§16 too many posts on one topic in a row are spread out")
    void topicVariety() {
        List<Candidate> pool = new ArrayList<>();
        for (int i = 0; i < 6; i++) pool.add(new Candidate(UUID.randomUUID(), UUID.randomUUID(), 7, "TEXT",
                Category.INTEREST, StoryType.RECOMMENDED, List.of(), 5.0 - i * 0.01, 5.0, true, t));
        for (int i = 0; i < 6; i++) pool.add(new Candidate(UUID.randomUUID(), UUID.randomUUID(), 8 + i, "TEXT",
                Category.INTEREST, StoryType.RECOMMENDED, List.of(), 4.7, 4.7, true, t));
        List<Candidate> page = FeedComposer.compose(sorted(pool), 8, new SessionState(), props).items();
        long topicSeven = page.stream().filter(c -> Integer.valueOf(7).equals(c.topicId())).count();
        assertThat(topicSeven).isLessThan(page.size());     // not all eight slots on the highest-scoring topic
    }
}
