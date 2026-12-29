package ak.dev.nibras.app.post.comments;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.comments.CommentCursor.Key;
import ak.dev.nibras.app.post.comments.CommentCursor.Scope;
import ak.dev.nibras.app.post.comments.CommentCursor.Sort;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.*;

/** docs/fixes/BRIEF.md acceptance 14, 15, 17, 21 and edge cases 12, 15, 29 — on generated rows, no real data. */
class CommentPagerTest {

    static final UUID ME = new UUID(0, 1), FRIEND = new UUID(0, 2), OTHER = new UUID(0, 3), BLOCKED = new UUID(0, 4);
    static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    static CommentByPostEntity row(int i, Instant at, UUID author) {
        return CommentByPostEntity.builder().postId(new UUID(9, 9)).createdAt(at)
                .commentId(new UUID(1, i)).authorId(author).deleted(false).build();
    }

    /** 1,000 comments; every 3 share one millisecond (ties); authors rotate; some deleted, one held. */
    static List<CommentByPostEntity> thread() {
        List<CommentByPostEntity> rows = new ArrayList<>();
        UUID[] authors = {ME, FRIEND, OTHER, BLOCKED, OTHER};
        for (int i = 0; i < 1000; i++) {
            CommentByPostEntity r = row(i, T0.plusMillis(i / 3), authors[i % authors.length]);
            if (i % 97 == 0) r.setDeleted(true);
            if (i == 500) { r.setModerationStatus("PENDING"); r.setAuthorId(OTHER); }
            rows.add(r);
        }
        Comparator<CommentByPostEntity> key = Comparator.comparing(CommentByPostEntity::getCreatedAt)
                .thenComparing(r -> r.getCommentId().toString());
        rows.sort(key);
        return rows;
    }

    static final Comparator<CommentByPostEntity> ASC = Comparator.comparing(CommentByPostEntity::getCreatedAt)
            .thenComparing(r -> r.getCommentId().toString());

    /** What Cassandra does for the keyset queries: rows strictly after (at, id) in the chosen direction. */
    static CommentPager.Source source(List<CommentByPostEntity> rows, boolean newest) {
        List<CommentByPostEntity> ordered = new ArrayList<>(rows);
        if (newest) Collections.reverse(ordered);
        return (after, k, n) -> {
            CommentByPostEntity probe = after != null ? after
                    : k == null ? null : row(0, Instant.parse(k.a()), null);
            if (probe != null && after == null) probe.setCommentId(UUID.fromString(k.id()));
            List<CommentByPostEntity> out = new ArrayList<>();
            for (CommentByPostEntity r : ordered) {
                if (probe != null) {
                    int c = ASC.compare(r, probe);
                    if (newest ? c >= 0 : c <= 0) continue;
                }
                out.add(r);
                if (out.size() == n) break;
            }
            return out;
        };
    }

    static Predicate<CommentByPostEntity> show(Scope scope) {
        Set<UUID> following = Set.of(FRIEND);
        return r -> !Boolean.TRUE.equals(r.getDeleted()) && !BLOCKED.equals(r.getAuthorId())
                && CommentPager.heldVisible(r.getModerationStatus(), r.getAuthorId(), ME)
                && switch (scope) { case ALL -> true; case MINE -> ME.equals(r.getAuthorId()); case FOLLOWING -> following.contains(r.getAuthorId()); };
    }

    static List<CommentByPostEntity> readAll(List<CommentByPostEntity> rows, Sort sort, Scope scope, int limit) {
        List<CommentByPostEntity> got = new ArrayList<>();
        String cursor = null;
        for (int guard = 0; guard < 2000; guard++) {
            Key start = CommentCursor.decode(cursor, sort, scope);
            CommentPager.Page p = CommentPager.keyset(source(rows, sort == Sort.NEWEST), show(scope), sort, scope, start, limit);
            got.addAll(p.rows());
            assertThat(p.rows().size()).isLessThanOrEqualTo(limit);
            if (!p.hasMore()) { assertThat(p.nextCursor()).isNull(); return got; }
            cursor = p.nextCursor();
        }
        throw new AssertionError("did not end");
    }

    @Test
    void oldestAndNewestPageThroughWithNoDuplicateAndNoGap_inEveryScope() {
        List<CommentByPostEntity> rows = thread();
        for (Scope scope : Scope.values()) for (Sort sort : List.of(Sort.OLDEST, Sort.NEWEST)) for (int limit : List.of(1, 7, 20, 50)) {
            List<CommentByPostEntity> expected = rows.stream().filter(show(scope)).sorted(sort == Sort.NEWEST ? ASC.reversed() : ASC).toList();
            List<CommentByPostEntity> got = readAll(rows, sort, scope, limit);
            assertThat(got).as("%s %s limit %d", sort, scope, limit).containsExactlyElementsOf(expected);
        }
    }

    @Test
    void scopesAreCorrect_andHiddenRowsNeverAppear() {
        List<CommentByPostEntity> rows = thread();
        assertThat(readAll(rows, Sort.NEWEST, Scope.MINE, 20)).allMatch(r -> ME.equals(r.getAuthorId())).isNotEmpty();
        assertThat(readAll(rows, Sort.OLDEST, Scope.FOLLOWING, 20)).allMatch(r -> FRIEND.equals(r.getAuthorId())).isNotEmpty();
        List<CommentByPostEntity> all = readAll(rows, Sort.OLDEST, Scope.ALL, 20);
        assertThat(all).noneMatch(r -> Boolean.TRUE.equals(r.getDeleted()) || BLOCKED.equals(r.getAuthorId()) || "PENDING".equals(r.getModerationStatus()));
    }

    @Test
    void sparseFilterEndsAPageEarlyButSkipsNothing() {
        List<CommentByPostEntity> rows = new ArrayList<>();
        for (int i = 0; i < 2500; i++) rows.add(row(i, T0.plusSeconds(i), i == 2400 ? ME : OTHER));
        rows.sort(ASC);
        CommentPager.Page first = CommentPager.keyset(source(rows, false), show(Scope.MINE), Sort.OLDEST, Scope.MINE, null, 20);
        assertThat(first.rows()).isEmpty();
        assertThat(first.hasMore()).isTrue();                     // scan cap reached; the cursor carries on from there
        assertThat(readAll(rows, Sort.OLDEST, Scope.MINE, 20)).extracting(CommentByPostEntity::getAuthorId).containsExactly(ME);
    }

    @Test
    void relevant_100LikesBeat3DaysOfAge_1LikeDoesNot() {
        Instant now = T0.plus(Duration.ofDays(10));
        double fresh = CommentPager.score(now, 0, 0);
        assertThat(CommentPager.score(now.minus(Duration.ofDays(3)), 100, 0)).isGreaterThan(fresh);
        assertThat(CommentPager.score(now.minus(Duration.ofDays(3)), 1, 0)).isLessThan(fresh);
        assertThat(CommentPager.score(now.minus(Duration.ofHours(12)), 1, 0)).isGreaterThan(fresh);   // 1 like ≈ 1 day
        assertThat(CommentPager.score(now, Long.MAX_VALUE / 4, Long.MAX_VALUE / 4)).isFinite();        // edge case 29
        assertThat(CommentPager.score(now, 0, 1)).isGreaterThan(CommentPager.score(now, 1, 0));        // a reply counts double
    }

    @Test
    void relevantPagesWithNoDuplicateAndNoGap_evenWithEqualScores() {
        List<CommentByPostEntity> window = thread();
        Map<UUID, long[]> counts = new HashMap<>();
        for (int i = 0; i < window.size(); i++) counts.put(window.get(i).getCommentId(), new long[]{i % 4 == 0 ? 0 : i % 13, 0});
        for (Scope scope : Scope.values()) for (int limit : List.of(1, 20, 50)) {
            List<CommentByPostEntity> got = new ArrayList<>();
            String cursor = null;
            do {
                CommentPager.Page p = CommentPager.relevant(window, counts, show(scope), scope, CommentCursor.decode(cursor, Sort.RELEVANT, scope), limit);
                got.addAll(p.rows());
                cursor = p.nextCursor();
            } while (cursor != null);
            List<CommentByPostEntity> visible = window.stream().filter(show(scope)).toList();
            assertThat(got).as("%s %d", scope, limit).hasSameSizeAs(visible).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(visible);
            for (int i = 1; i < got.size(); i++) {
                long[] a = counts.get(got.get(i - 1).getCommentId()), b = counts.get(got.get(i).getCommentId());
                assertThat(CommentPager.score(got.get(i - 1).getCreatedAt(), a[0], a[1]))
                        .isGreaterThanOrEqualTo(CommentPager.score(got.get(i).getCreatedAt(), b[0], b[1]));
            }
        }
    }

    @Test
    void cursorIsBoundToSortAndScope_andDamageIsRefused() {
        String c = CommentCursor.encode(Sort.NEWEST, Scope.ALL, new Key(T0.toString(), new UUID(1, 1).toString()));
        assertThat(CommentCursor.decode(c, Sort.NEWEST, Scope.ALL)).isNotNull();
        assertInvalid(() -> CommentCursor.decode(c, Sort.OLDEST, Scope.ALL));
        assertInvalid(() -> CommentCursor.decode(c, Sort.NEWEST, Scope.MINE));
        assertInvalid(() -> CommentCursor.decode(c.substring(0, c.length() - 3), Sort.NEWEST, Scope.ALL));
        assertInvalid(() -> CommentCursor.decode("x".repeat(600), Sort.NEWEST, Scope.ALL));
        String v2 = Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"v\":2,\"s\":\"newest\",\"h\":\"" + CommentCursor.hash(Scope.ALL) + "\",\"k\":[\"" + T0 + "\",\"" + new UUID(1, 1) + "\"]}").getBytes(StandardCharsets.UTF_8));
        assertInvalid(() -> CommentCursor.decode(v2, Sort.NEWEST, Scope.ALL));
        String nan = CommentCursor.encode(Sort.RELEVANT, Scope.ALL, new Key("NaN", new UUID(1, 1).toString()));
        assertInvalid(() -> CommentCursor.decode(nan, Sort.RELEVANT, Scope.ALL));
        assertThat(CommentCursor.decode(null, Sort.NEWEST, Scope.ALL)).isNull();
    }

    @Test
    void unknownSortOrScopeIs400_absentIsTheDefault() {
        assertThat(CommentCursor.sort(null)).isEqualTo(Sort.RELEVANT);
        assertThat(CommentCursor.scope("")).isEqualTo(Scope.ALL);
        assertThatThrownBy(() -> CommentCursor.sort("top")).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> CommentCursor.scope("friends")).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> CommentCursor.sort("NEWEST")).isInstanceOf(AppException.class);
    }

    @Test
    void filterHashMatchesTheAppsFilterHash() {
        // sortFilter.ts filterHash('comments', defaults) — FNV-1a over "scope=all&from=&to="
        long h = 0x811c9dc5L;
        for (char ch : "scope=all&from=&to=".toCharArray()) { h ^= ch; h = (h * 0x01000193L) & 0xffffffffL; }
        assertThat(CommentCursor.hash(Scope.ALL)).isEqualTo(String.format("%08x", h));
        assertThat(CommentCursor.hash(Scope.ALL)).isNotEqualTo(CommentCursor.hash(Scope.MINE));
    }

    private static void assertInvalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable f) {
        assertThatThrownBy(f).isInstanceOf(AppException.class)
                .extracting(e -> ((AppException) e).getErrorCode()).isEqualTo(CommentCursor.INVALID_CURSOR);
    }
}
