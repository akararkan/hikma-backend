package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.cassandra.entity.UserActivityByTypeEntity;
import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReactionByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ActivityQueryServiceTest {

    final UUID me = UUID.randomUUID();
    final ActivityCursor cursors = new ActivityCursor("test-secret");
    final ActivityViewByUserRepository viewTimes = mock(ActivityViewByUserRepository.class);
    final ActivityViewStateRepository viewStates = mock(ActivityViewStateRepository.class);
    final ActivityLikesPageRepository likes = mock(ActivityLikesPageRepository.class);
    final ActivityTypePageRepository typePages = mock(ActivityTypePageRepository.class);
    final SaveByUserRepository saves = mock(SaveByUserRepository.class);
    final CommentLookupRepository lookups = mock(CommentLookupRepository.class);
    final CommentByPostRepository comments = mock(CommentByPostRepository.class);
    final ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final ActivityContentResolver resolver = mock(ActivityContentResolver.class);
    final ActivitySettingsService settings = mock(ActivitySettingsService.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    final ActivityQueryService svc = new ActivityQueryService(cursors, viewTimes, viewStates, likes, typePages, saves,
            lookups, comments, replies, posts, resolver, settings, redis);

    /** The app's Jackson setup for nulls (spring.jackson2.default-property-inclusion: non_null). */
    final ObjectMapper json = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);

    static ActivityQueryService.ListRequest req(String cursor, Integer limit) {
        return new ActivityQueryService.ListRequest(cursor, limit, null, null, null, null);
    }

    // ── parameters ───────────────────────────────────────────────────────

    @Test void limitDefaultsTo30AndClampsTo1And60() {
        assertEquals(30, ActivityQueryService.clampLimit(null));
        assertEquals(60, ActivityQueryService.clampLimit(61));
        assertEquals(60, ActivityQueryService.clampLimit(10_000));
        assertEquals(1, ActivityQueryService.clampLimit(0));
        assertEquals(1, ActivityQueryService.clampLimit(-5));
        assertEquals(17, ActivityQueryService.clampLimit(17));

        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of());
        svc.list(me, ActivityCategory.LIKES, req(null, 61));
        verify(likes).pageDesc(eq(me), any(), any(), eq(61));               // 60 + 1: the "is there more" row
    }

    @Test void fromAtOrAfterToIsInvalidRange() {
        for (String[] r : List.of(new String[]{"2026-12-02T00:00:00Z", "2026-12-01T00:00:00Z"},
                                  new String[]{"2026-12-01T00:00:00Z", "2026-12-01T00:00:00Z"})) {
            AppException ex = assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.LIKES,
                    new ActivityQueryService.ListRequest(null, null, null, r[0], r[1], null)));
            assertEquals("INVALID_RANGE", ex.getErrorCode());
            assertEquals(400, ex.getStatus().value());
        }
        assertEquals("INVALID_RANGE", assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.LIKES,
                new ActivityQueryService.ListRequest(null, null, null, "yesterday", null, null))).getErrorCode());
        assertEquals("INVALID_RANGE", assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.LIKES,
                new ActivityQueryService.ListRequest(null, null, null, null, null, "sideways"))).getErrorCode());
        assertEquals("INVALID_RANGE", assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.REELS,
                new ActivityQueryService.ListRequest(null, null, "reel", null, null, null))).getErrorCode());
        verifyNoInteractions(likes, viewTimes);
    }

    @Test void fromIsInclusiveToIsExclusiveAndPassedThrough() {
        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of());
        svc.list(me, ActivityCategory.LIKES, new ActivityQueryService.ListRequest(null, 10, null,
                "2026-12-01T00:00:00Z", "2026-12-02T00:00:00.000500Z", null));
        verify(likes).pageDesc(me, Instant.parse("2026-12-01T00:00:00Z"),
                Instant.parse("2026-12-02T00:00:00.001Z"), 11);              // sub-ms "to" rounds up, stays exclusive
    }

    @Test void cursorFromAnotherFilterIsInvalidCursor() {
        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(likeRows(3));
        stubResolverAllAvailable();
        String next = svc.list(me, ActivityCategory.LIKES, req(null, 2)).nextCursor();
        assertNotNull(next);
        AppException ex = assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.LIKES,
                new ActivityQueryService.ListRequest(next, 2, "reel", null, null, null)));
        assertEquals("INVALID_CURSOR", ex.getErrorCode());
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.LIKES, req(next + "x", 2))).getErrorCode());
    }

    // ── placeholders ─────────────────────────────────────────────────────

    @Test void unavailableLikeIsAPlaceholderWithNoContentFields() throws Exception {
        UUID ok = UUID.randomUUID(), gone = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-24T07:12:09.123Z");
        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                new ReactionByUserEntity(me, t, ok), new ReactionByUserEntity(me, t.minusSeconds(5), gone)));
        when(resolver.resolve(eq(me), anyCollection())).thenReturn(Map.of(
                ok, available(ok, "post"),
                gone, new ActivityContentResolver.Resolved(post(gone, "POST", "REMOVED"), null)));

        ActivityDtos.Page page = svc.list(me, ActivityCategory.LIKES, req(null, 30));
        assertNull(page.nextCursor());
        JsonNode items = json.readTree(json.writeValueAsString(page)).get("items");
        assertEquals(2, items.size());
        assertEquals("2026-12-24T07:12:09.123Z", items.get(0).get("at").asText());
        assertTrue(items.get(0).get("available").asBoolean());
        assertEquals("cap", items.get(0).get("content").get("caption").asText());
        assertEquals(Set.of("id", "category", "at", "available", "content", "view", "comment", "search"),
                fieldNames(items.get(0)), "an available row has every key, as in the contract's example");
        assertTrue(items.get(0).get("comment").isNull());
        assertTrue(items.get(0).get("search").isNull());
        assertTrue(items.get(0).get("view").isNull(), "view is only set for reels and posts");
        assertEquals(Set.of("id", "kind", "caption", "thumbUrl", "aspect", "durationMs", "author"),
                fieldNames(items.get(0).get("content")));

        JsonNode ph = items.get(1);
        assertEquals(Set.of("id", "category", "at", "available"), fieldNames(ph));
        assertFalse(ph.get("available").asBoolean());
        assertEquals(gone.toString(), ph.get("id").asText());
        assertFalse(json.writeValueAsString(ph).contains("cap"));
        assertTrue(json.writeValueAsString(page).contains("\"nextCursor\":null"));
    }

    @Test void commentOnUnavailablePostKeepsOnlyTheUsersOwnIdAndText() throws Exception {
        UUID commentId = UUID.randomUUID(), postId = UUID.randomUUID();
        Instant at = Instant.parse("2026-12-20T10:00:00Z"), created = at.minusMillis(40);
        when(typePages.pageDesc(eq(me), eq("POST_COMMENT"), any(), any(), anyInt()))
                .thenReturn(List.of(activity("POST_COMMENT", at, null, commentId)));
        when(lookups.findAllById(anyIterable())).thenReturn(List.of(CommentLookupEntity.builder()
                .commentId(commentId).postId(postId).authorId(me).createdAt(created).reply(false).build()));
        when(comments.findRow(postId, created, commentId)).thenReturn(Optional.of(CommentByPostEntity.builder()
                .postId(postId).createdAt(created).commentId(commentId).authorId(me).textContent("my words").build()));
        when(resolver.resolve(eq(me), anyCollection()))
                .thenReturn(Map.of(postId, new ActivityContentResolver.Resolved(null, null)));

        JsonNode item = json.readTree(json.writeValueAsString(
                svc.list(me, ActivityCategory.COMMENTS, req(null, 30)).items().get(0)));
        assertEquals(Set.of("id", "category", "at", "available", "comment"), fieldNames(item));
        assertEquals(Set.of("id", "text"), fieldNames(item.get("comment")));
        assertEquals("my words", item.get("comment").get("text").asText());
        assertFalse(json.writeValueAsString(item).contains(postId.toString()), "no content id for a placeholder");
    }

    @Test void deletedCommentsAreSkipped() throws Exception {
        UUID live = UUID.randomUUID(), hardDeleted = UUID.randomUUID(), threadGone = UUID.randomUUID();
        UUID postId = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-20T10:00:00Z");
        when(typePages.pageDesc(eq(me), eq("POST_COMMENT"), any(), any(), anyInt())).thenReturn(List.of(
                activity("POST_COMMENT", t, null, live),
                activity("POST_COMMENT", t.minusSeconds(1), null, hardDeleted),
                activity("POST_COMMENT", t.minusSeconds(2), null, threadGone)));
        when(lookups.findAllById(anyIterable())).thenReturn(List.of(
                CommentLookupEntity.builder().commentId(live).postId(postId).authorId(me).createdAt(t).reply(false).build(),
                CommentLookupEntity.builder().commentId(threadGone).postId(postId).authorId(me).createdAt(t).reply(false).build()));
        when(comments.findRow(postId, t, live)).thenReturn(Optional.of(CommentByPostEntity.builder()
                .postId(postId).createdAt(t).commentId(live).authorId(me).textContent("hi").build()));
        when(comments.findRow(postId, t, threadGone)).thenReturn(Optional.empty());     // the post's cascade removed it
        when(resolver.resolve(eq(me), anyCollection())).thenReturn(Map.of(postId, available(postId, "post")));

        List<ActivityDtos.Item> items = svc.list(me, ActivityCategory.COMMENTS, req(null, 30)).items();
        assertEquals(1, items.size());
        assertEquals(live.toString(), items.get(0).id());
        assertEquals(postId.toString(), items.get(0).comment().postId());
        JsonNode wire = json.readTree(json.writeValueAsString(items.get(0)));
        assertEquals(Set.of("id", "text", "postId", "parentId"), fieldNames(wire.get("comment")));
        assertTrue(wire.get("comment").get("parentId").isNull());
    }

    @Test void supersededViewRowsAreNotListedAndCountsComeFromTheState() {
        UUID reel = UUID.randomUUID(), moved = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-24T07:00:00Z");
        when(viewTimes.pageDesc(eq(me), eq("reel"), any(), any(), anyInt())).thenReturn(List.of(
                ActivityViewByUserEntity.builder().userId(me).lastViewedAt(now).contentType("reel").contentId(reel).build(),
                ActivityViewByUserEntity.builder().userId(me).lastViewedAt(now.minusSeconds(600)).contentType("reel")
                        .contentId(moved).build()));
        when(viewStates.findAllByUserIdAndContentTypeAndContentIdIn(eq(me), eq("reel"), anyCollection())).thenReturn(List.of(
                ActivityViewStateEntity.builder().userId(me).contentType("reel").contentId(reel).lastViewedAt(now)
                        .viewCount(3).watchMs(9000L).completed(false).build(),
                ActivityViewStateEntity.builder().userId(me).contentType("reel").contentId(moved)
                        .lastViewedAt(now.plusSeconds(60)).viewCount(1).watchMs(1L).build()));   // it moved on
        when(resolver.resolve(eq(me), anyCollection())).thenReturn(Map.of(reel, available(reel, "reel")));

        List<ActivityDtos.Item> items = svc.list(me, ActivityCategory.REELS, req(null, 30)).items();
        assertEquals(1, items.size());
        assertEquals(new ActivityDtos.View(3, 9000L, false), items.get(0).view());
    }

    @Test void likesTypeFilterUsesTheStoredPostType() {
        UUID reel = UUID.randomUUID(), image = UUID.randomUUID(), removedReel = UUID.randomUUID(), vanished = UUID.randomUUID();
        Instant t = Instant.parse("2026-12-24T07:00:00Z");
        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                new ReactionByUserEntity(me, t, reel), new ReactionByUserEntity(me, t.minusSeconds(1), image),
                new ReactionByUserEntity(me, t.minusSeconds(2), removedReel), new ReactionByUserEntity(me, t.minusSeconds(3), vanished)));
        when(resolver.resolve(eq(me), anyCollection())).thenReturn(Map.of(
                reel, available(reel, "reel"), image, available(image, "post"),
                removedReel, new ActivityContentResolver.Resolved(post(removedReel, "REEL", "REMOVED"), null),
                vanished, new ActivityContentResolver.Resolved(null, null)));

        List<ActivityDtos.Item> reels = svc.list(me, ActivityCategory.LIKES,
                new ActivityQueryService.ListRequest(null, 30, "reel", null, null, null)).items();
        assertEquals(List.of(reel.toString(), removedReel.toString()), reels.stream().map(ActivityDtos.Item::id).toList());
        assertFalse(reels.get(1).available());
        assertEquals(4, svc.list(me, ActivityCategory.LIKES, req(null, 30)).items().size());
    }

    // ── keyset paging ────────────────────────────────────────────────────

    /** In-memory table with the same "time, then id" order and the same two keyset reads the repositories make. */
    record Row(Instant at, UUID id) {}

    static ActivityQueryService.Source<Row> source(List<Row> table) {
        Comparator<Row> desc = Comparator.comparing(Row::at, Comparator.reverseOrder()).thenComparing(Row::id);
        return new ActivityQueryService.Source<>() {
            public List<Row> page(Instant from, Instant to, boolean asc, int n) {
                return table.stream().filter(r -> !r.at().isBefore(from) && r.at().isBefore(to))
                        .sorted(asc ? desc.reversed() : desc).limit(n).toList();
            }
            public List<Row> ties(Instant at, UUID tie, boolean asc, int n) {
                return table.stream().filter(r -> r.at().equals(at) && (asc ? r.id().compareTo(tie) < 0 : r.id().compareTo(tie) > 0))
                        .sorted(asc ? desc.reversed() : desc).limit(n).toList();
            }
            public ActivityCursor.Position position(Row r) { return new ActivityCursor.Position(r.at(), r.id()); }
        };
    }

    static List<Row> tableWithTies() {
        List<Row> t = new ArrayList<>();
        Instant base = Instant.parse("2026-12-24T07:00:00Z");
        for (int i = 0; i < 9; i++) t.add(new Row(base.plusMillis(i / 3), UUID.randomUUID()));   // three rows per ms
        return t;
    }

    static List<Row> walk(List<Row> table, boolean asc, int limit, Function<List<Row>, List<ActivityDtos.Item>> mapper) {
        List<Row> seen = new ArrayList<>();
        Map<String, Row> byId = new HashMap<>();
        table.forEach(r -> byId.put(r.id().toString(), r));
        ActivityCursor.Position pos = null;
        for (int guard = 0; guard < 100; guard++) {
            ActivityQueryService.Page p = ActivityQueryService.scan(ActivityQueryService.MIN_TIME,
                    ActivityQueryService.MAX_TIME, pos, asc, limit, source(table), mapper);
            p.items().forEach(it -> seen.add(byId.get(it.id())));
            if (p.next() == null) return seen;
            pos = p.next();
        }
        fail("paging did not end");
        return seen;
    }

    static Function<List<Row>, List<ActivityDtos.Item>> keepAll() {
        return rows -> rows.stream().map(r -> ActivityDtos.Item.available(r.id().toString(), ActivityCategory.LIKES,
                r.at(), null, null, null, null)).toList();
    }

    @Test void pagesNeverSkipOrRepeatRowsThatShareAMillisecond() {
        List<Row> table = tableWithTies();
        Comparator<Row> desc = Comparator.comparing(Row::at, Comparator.reverseOrder()).thenComparing(Row::id);
        for (int limit = 1; limit <= 4; limit++) {
            assertEquals(table.stream().sorted(desc).toList(), walk(table, false, limit, keepAll()), "desc, limit " + limit);
            assertEquals(table.stream().sorted(desc.reversed()).toList(), walk(table, true, limit, keepAll()), "asc, limit " + limit);
        }
    }

    @Test void exactlyOnePageHasNoNextCursor() {
        List<Row> table = tableWithTies().subList(0, 4);
        ActivityQueryService.Page p = ActivityQueryService.scan(ActivityQueryService.MIN_TIME,
                ActivityQueryService.MAX_TIME, null, false, 4, source(table), keepAll());
        assertEquals(4, p.items().size());
        assertNull(p.next());
        ActivityQueryService.Page q = ActivityQueryService.scan(ActivityQueryService.MIN_TIME,
                ActivityQueryService.MAX_TIME, null, false, 3, source(table), keepAll());
        assertEquals(3, q.items().size());
        assertNotNull(q.next());
    }

    @Test void droppedRowsAreBoundedByTheScanBudgetAndPagingStillCompletes() {
        List<Row> table = new ArrayList<>();
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        for (int i = 0; i < 2_500; i++) table.add(new Row(base.plusSeconds(i), UUID.randomUUID()));
        Set<UUID> keep = Set.of(table.get(10).id(), table.get(2_400).id());
        Function<List<Row>, List<ActivityDtos.Item>> sparse = rows -> rows.stream()
                .map(r -> keep.contains(r.id()) ? ActivityDtos.Item.available(r.id().toString(), ActivityCategory.LIKES,
                        r.at(), null, null, null, null) : null).toList();
        ActivityQueryService.Page first = ActivityQueryService.scan(ActivityQueryService.MIN_TIME,
                ActivityQueryService.MAX_TIME, null, false, 30, source(table), sparse);
        assertTrue(first.scanned() <= ActivityQueryService.SCAN_BUDGET + ActivityQueryService.MAX_CHUNK);
        assertNotNull(first.next(), "budget spent: a cursor to continue");
        assertEquals(List.of(table.get(2_400), table.get(10)), walk(table, false, 30, sparse));
    }

    @Test void secondPageOfTheServiceStartsAfterTheCursor() {
        List<ReactionByUserEntity> rows = likeRows(5);
        when(likes.pageDesc(eq(me), any(), any(), anyInt())).thenAnswer(i -> {
            Instant to = i.getArgument(2);
            int n = i.getArgument(3);
            return rows.stream().filter(r -> r.getCreatedAt().isBefore(to)).limit(n).toList();
        });
        when(likes.tiesDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of());
        stubResolverAllAvailable();
        ActivityDtos.Page p1 = svc.list(me, ActivityCategory.LIKES, req(null, 2));
        ActivityDtos.Page p2 = svc.list(me, ActivityCategory.LIKES, req(p1.nextCursor(), 2));
        ActivityDtos.Page p3 = svc.list(me, ActivityCategory.LIKES, req(p2.nextCursor(), 2));
        List<String> ids = new ArrayList<>();
        for (ActivityDtos.Page p : List.of(p1, p2, p3)) p.items().forEach(it -> ids.add(it.id()));
        assertEquals(rows.stream().map(r -> r.getPostId().toString()).toList(), ids);
        assertNull(p3.nextCursor());
    }

    // ── searches ─────────────────────────────────────────────────────────

    @Test void searchesShowEachNormalisedTermOnceNewestWins() {
        Instant t = Instant.parse("2026-12-24T07:00:00Z");
        UUID newestOlive = UUID.randomUUID();
        when(typePages.pageDesc(eq(me), eq("GLOBAL_SEARCH"), any(), any(), anyInt())).thenReturn(List.of(
                search("GLOBAL_SEARCH", t, "Olive  Oil", newestOlive),
                search("GLOBAL_SEARCH", t.minusSeconds(60), "\u0643\u062A\u064A\u0628", UUID.randomUUID()),
                search("GLOBAL_SEARCH", t.minusSeconds(120), "olive oil", UUID.randomUUID())));
        when(typePages.pageDesc(eq(me), eq("HASHTAG_SEARCH"), any(), any(), anyInt())).thenReturn(List.of(
                search("HASHTAG_SEARCH", t.minusSeconds(30), "#gaza", UUID.randomUUID()),
                search("HASHTAG_SEARCH", t.minusSeconds(90), "\u06A9\u062A\u06CC\u0628", UUID.randomUUID())));

        List<ActivityDtos.Item> items = svc.list(me, ActivityCategory.SEARCHES, req(null, 30)).items();
        assertEquals(3, items.size());
        assertEquals(newestOlive.toString(), items.get(0).id());
        assertEquals(new ActivityDtos.SearchRef("Olive  Oil", "text"), items.get(0).search(), "returned as typed");
        assertEquals(new ActivityDtos.SearchRef("#gaza", "hashtag"), items.get(1).search());
        assertEquals("\u0643\u062A\u064A\u0628", items.get(2).search().term(), "the newer spelling wins");
        assertNull(items.get(0).content());

        ActivityDtos.Page p1 = svc.list(me, ActivityCategory.SEARCHES, req(null, 2));
        ActivityDtos.Page p2 = svc.list(me, ActivityCategory.SEARCHES, req(p1.nextCursor(), 2));
        assertEquals(1, p2.items().size());
        assertEquals(items.get(2).id(), p2.items().get(0).id());
        assertNull(p2.nextCursor());

        List<ActivityDtos.Item> asc = svc.list(me, ActivityCategory.SEARCHES,
                new ActivityQueryService.ListRequest(null, 30, null, null, null, "asc")).items();
        assertEquals(items.reversed(), asc);
    }

    // ── summary ──────────────────────────────────────────────────────────

    @Test void summaryCountsAreCappedCachedAndCommentsCountOnlyLiveOnes() {
        when(redis.cachedCounts(me)).thenReturn(Optional.empty());
        when(settings.get(me)).thenReturn(new ActivityDtos.Settings(true, 90));
        List<ActivityViewStateEntity> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) many.add(new ActivityViewStateEntity());
        when(viewStates.listType(me, "reel", ActivityQueryService.COUNT_CAP)).thenReturn(many);
        when(viewStates.listType(me, "post", ActivityQueryService.COUNT_CAP)).thenReturn(List.of());
        when(likes.newest(me, ActivityQueryService.COUNT_CAP)).thenReturn(likeRows(3));
        when(saves.firstPage(me, ActivityQueryService.COUNT_CAP)).thenReturn(List.of());
        UUID c1 = UUID.randomUUID(), c2 = UUID.randomUUID(), c3 = UUID.randomUUID();
        UUID livePost = UUID.randomUUID(), deletedPost = UUID.randomUUID();
        Instant t = Instant.now();
        when(typePages.newest(me, "POST_COMMENT", ActivityQueryService.COUNT_CAP)).thenReturn(List.of(
                activity("POST_COMMENT", t, null, c1), activity("POST_COMMENT", t, null, c2),
                activity("POST_COMMENT", t, null, c3)));
        when(lookups.findAllById(anyIterable())).thenReturn(List.of(
                CommentLookupEntity.builder().commentId(c1).postId(livePost).authorId(me).build(),
                CommentLookupEntity.builder().commentId(c2).postId(deletedPost).authorId(me).build()));   // c3: gone
        when(posts.findAllById(anyIterable())).thenReturn(List.of(post(livePost, "POST", "PUBLISHED"),
                post(deletedPost, "POST", "DELETED")));
        when(typePages.newest(eq(me), eq("GLOBAL_SEARCH"), anyInt())).thenReturn(List.of(
                search("GLOBAL_SEARCH", t, "a", UUID.randomUUID()), search("GLOBAL_SEARCH", t, " A ", UUID.randomUUID())));
        when(typePages.newest(eq(me), eq("HASHTAG_SEARCH"), anyInt())).thenReturn(List.of());

        ActivityDtos.Summary s = svc.summary(me);
        assertEquals(Map.of("reels", 12L, "posts", 0L, "likes", 3L, "comments", 1L, "saves", 0L, "searches", 1L), s.counts());
        assertEquals(10_000, s.countCap());
        assertTrue(s.historyPaused());
        assertEquals(90, s.autoDeleteDays());
        verify(redis).cacheCounts(me, s.counts());

        when(redis.cachedCounts(me)).thenReturn(Optional.of(Map.of("likes", 10_000L)));
        assertEquals(10_000L, svc.summary(me).counts().get("likes"));
        verify(likes, times(1)).newest(any(), anyInt());                    // the second call was served from Redis
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private void stubResolverAllAvailable() {
        when(resolver.resolve(eq(me), anyCollection())).thenAnswer(i -> {
            Map<UUID, ActivityContentResolver.Resolved> m = new HashMap<>();
            for (Object o : (Collection<?>) i.getArgument(1)) m.put((UUID) o, available((UUID) o, "post"));
            return m;
        });
    }

    private List<ReactionByUserEntity> likeRows(int n) {
        List<ReactionByUserEntity> out = new ArrayList<>();
        Instant t = Instant.parse("2026-12-24T07:00:00Z");
        for (int i = 0; i < n; i++) out.add(new ReactionByUserEntity(me, t.minusSeconds(i), UUID.randomUUID()));
        return out;
    }

    static ActivityContentResolver.Resolved available(UUID id, String kind) {
        UUID author = UUID.randomUUID();
        return new ActivityContentResolver.Resolved(post(id, "reel".equals(kind) ? "REEL" : "POST", "PUBLISHED"),
                new ActivityDtos.Content(id.toString(), kind, "cap", "https://cdn.test/t.webp", 0.5625, 15_000L,
                        new ActivityDtos.Author(author.toString(), "Name", "handle", false, null)));
    }

    static PostByIdEntity post(UUID id, String type, String status) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(id);
        p.setPostType(type);
        p.setStatus(status);
        p.setAuthorId(UUID.randomUUID());
        return p;
    }

    private UserActivityByTypeEntity activity(String type, Instant at, String query, UUID commentId) {
        return UserActivityByTypeEntity.builder().userId(me).activityType(type).createdAt(at)
                .activityId(UUID.randomUUID()).query(query).commentId(commentId).build();
    }

    private UserActivityByTypeEntity search(String type, Instant at, String query, UUID id) {
        return UserActivityByTypeEntity.builder().userId(me).activityType(type).createdAt(at)
                .activityId(id).query(query).build();
    }

    private static Set<String> fieldNames(JsonNode n) {
        Set<String> s = new HashSet<>();
        n.fieldNames().forEachRemaining(s::add);
        return s;
    }
}
