package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.ActivityViewByUserEntity;
import ak.dev.nibras.app.common.exception.AppException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

/** "Most engaged" on Watched (docs/fixes/BRIEF.md §5.4, acceptance 18, 19, 21; edge cases 20, 23, 25). Generated rows. */
class ActivityMostEngagedTest {

    static final UUID ME = new UUID(7, 7);
    static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
    final ActivityCursor codec = new ActivityCursor("test-secret");

    static ActivityViewByUserEntity view(int i, Instant at, int views, boolean done) {
        return ActivityViewByUserEntity.builder().userId(ME).lastViewedAt(at).contentType("REEL")
                .contentId(new UUID(3, i)).viewCount(views).completed(done).build();
    }

    /** Maps every row to an item, except ids ending in 13 (content deleted by its owner → the mapper drops it). */
    static List<ActivityDtos.Item> map(List<ActivityViewByUserEntity> rows) {
        List<ActivityDtos.Item> out = new ArrayList<>();
        for (ActivityViewByUserEntity r : rows) {
            out.add(r.getContentId().getLeastSignificantBits() % 100 == 13 ? null
                    : ActivityDtos.Item.available(r.getContentId().toString(), ActivityCategory.REELS, r.getLastViewedAt(), null, null, null, null));
        }
        return out;
    }

    @Test
    void rewatchedAndFinishedBeatsSlightlyNewer() {
        long once = ActivityQueryService.engagement(NOW, 1, false);
        long fiveTimesYesterday = ActivityQueryService.engagement(NOW.minus(Duration.ofDays(1)), 5, true);   // 2·ln5 + 1 ≈ 4.2 days
        long twiceAWeekAgo = ActivityQueryService.engagement(NOW.minus(Duration.ofDays(7)), 2, false);       // 2·ln2 ≈ 1.4 days
        assertThat(fiveTimesYesterday).isGreaterThan(once);
        assertThat(twiceAWeekAgo).isLessThan(once);
        assertThat(ActivityQueryService.engagement(NOW, null, null)).isEqualTo(once);                       // missing = 1 view
        assertThat(ActivityQueryService.engagement(NOW, Integer.MAX_VALUE, true)).isPositive();
    }

    @Test
    void pagesThroughWithNoDuplicateAndNoGap_equalScoresIncluded_deletedDropped() {
        List<ActivityViewByUserEntity> window = new ArrayList<>();
        for (int i = 0; i < 400; i++) window.add(view(i, NOW.minusSeconds(i / 4 * 60L), 1 + i % 3, i % 2 == 0));   // ties by 4s
        window.sort(Comparator.comparing(ActivityViewByUserEntity::getLastViewedAt).reversed());
        ActivityCursor.Filters f = new ActivityCursor.Filters(ActivityCategory.REELS, null, null, null, ActivityCursor.SORT_RELEVANT);
        for (int limit : List.of(1, 7, 30)) {
            List<String> got = new ArrayList<>();
            String cursor = null;
            long prev = Long.MAX_VALUE;
            for (int guard = 0; guard < 1000; guard++) {
                ActivityQueryService.Page p = ActivityQueryService.mostEngaged(window, codec.decode(ME, f, cursor), limit, ActivityMostEngagedTest::map);
                assertThat(p.items().size()).isLessThanOrEqualTo(limit);
                for (ActivityDtos.Item it : p.items()) {
                    ActivityViewByUserEntity r = window.stream().filter(w -> w.getContentId().toString().equals(it.id())).findFirst().orElseThrow();
                    long s = ActivityQueryService.engagement(r.getLastViewedAt(), r.getViewCount(), r.getCompleted());
                    assertThat(s).isLessThanOrEqualTo(prev);
                    prev = s;
                    got.add(it.id());
                }
                if (p.next() == null) break;
                cursor = codec.encode(ME, f, p.next());
            }
            long expected = window.stream().filter(w -> w.getContentId().getLeastSignificantBits() % 100 != 13).count();
            assertThat(got).as("limit %d", limit).doesNotHaveDuplicates().hasSize((int) expected);
        }
    }

    @Test
    void oneRowPerContent_newestViewWins() {
        List<ActivityViewByUserEntity> window = List.of(view(1, NOW, 1, false), view(1, NOW.minus(Duration.ofDays(30)), 9, true), view(2, NOW.minusSeconds(5), 1, false));
        ActivityQueryService.Page p = ActivityQueryService.mostEngaged(window, null, 10, ActivityMostEngagedTest::map);
        assertThat(p.items()).extracting(ActivityDtos.Item::id).containsExactly(new UUID(3, 1).toString(), new UUID(3, 2).toString());
        assertThat(p.next()).isNull();
    }

    @Test
    void cursorIsBoundToTheSort() {
        ActivityCursor.Filters relevant = new ActivityCursor.Filters(ActivityCategory.REELS, null, null, null, ActivityCursor.SORT_RELEVANT);
        ActivityCursor.Filters newest = new ActivityCursor.Filters(ActivityCategory.REELS, null, null, null, false);
        ActivityCursor.Position pos = new ActivityCursor.Position(Instant.ofEpochMilli(ActivityQueryService.engagement(NOW, 2, true)), new UUID(3, 1));
        String c = codec.encode(ME, relevant, pos);
        assertThat(codec.decode(ME, relevant, c)).isEqualTo(pos);
        assertThatThrownBy(() -> codec.decode(ME, newest, c)).isInstanceOf(AppException.class);
        String old = codec.encode(ME, newest, new ActivityCursor.Position(NOW, new UUID(3, 1)));
        assertThatThrownBy(() -> codec.decode(ME, relevant, old)).isInstanceOf(AppException.class);
        // A relevant cursor with a date range is still accepted: its position is a score, not a time.
        ActivityCursor.Filters ranged = new ActivityCursor.Filters(ActivityCategory.REELS, null, NOW.minus(Duration.ofDays(2)), NOW, ActivityCursor.SORT_RELEVANT);
        assertThat(codec.decode(ME, ranged, codec.encode(ME, ranged, pos))).isEqualTo(pos);
    }

    @Test
    void sortValues() {
        assertThat(ActivityQueryService.parseSortMode(null)).isEqualTo(ActivityCursor.SORT_DESC);
        assertThat(ActivityQueryService.parseSortMode("asc")).isEqualTo(ActivityCursor.SORT_ASC);
        assertThat(ActivityQueryService.parseSortMode("relevant")).isEqualTo(ActivityCursor.SORT_RELEVANT);
        assertThatThrownBy(() -> ActivityQueryService.parseSortMode("top")).isInstanceOf(AppException.class);
        assertThat(ActivityQueryService.parseSort("asc")).isTrue();
        assertThat(ActivityQueryService.parseSort("relevant")).isFalse();
    }
}
