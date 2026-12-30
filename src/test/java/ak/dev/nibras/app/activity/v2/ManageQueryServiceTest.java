package ak.dev.nibras.app.activity.v2;

import ak.dev.nibras.app.activity.v2.cassandra.*;
import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.post.cassandra.entity.*;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The three manage tabs and their counts (AC1, AC2, AC9, E10): only the caller's rows, filters and sort, unavailable rows without
 * content, held and removed posts shown to their owner, dead comment rows dropped and repaired, counts without unavailable items.
 */
class ManageQueryServiceTest {

    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();
    final ObjectMapper json = new ObjectMapper();
    final ActivityCursor cursors = new ActivityCursor("test-secret");
    final ManagePostsPageRepository postPages = mock(ManagePostsPageRepository.class);
    final StoryByAuthorRepository stories = mock(StoryByAuthorRepository.class);
    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final CommentByAuthorRepository commentPages = mock(CommentByAuthorRepository.class);
    final CommentLookupRepository lookups = mock(CommentLookupRepository.class);
    final CommentByPostRepository comments = mock(CommentByPostRepository.class);
    final ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
    final ActivityLikesPageRepository likePages = mock(ActivityLikesPageRepository.class);
    final CommentReactionByUserRepository commentLikes = mock(CommentReactionByUserRepository.class);
    final ActivityContentResolver resolver = mock(ActivityContentResolver.class);
    final PostHydrator hydrator = mock(PostHydrator.class);
    final ActivityRedisState redis = mock(ActivityRedisState.class);
    ManageQueryService svc;

    @BeforeEach void wire() {
        svc = new ManageQueryService(cursors, postPages, stories, posts, commentPages, lookups, comments, replies, likePages,
                commentLikes, resolver, hydrator, redis);
        when(redis.cachedManageCounts(any())).thenReturn(Optional.empty());
        when(stories.activeStories(any())).thenReturn(List.of());
    }

    static final Instant T = Instant.parse("2026-12-20T10:00:00Z");

    ManageQueryService.ListRequest req(String type, String from, String to, String sort, String cursor) {
        return new ManageQueryService.ListRequest(cursor, null, type, from, to, sort);
    }

    PostByIdEntity post(UUID id, UUID author, String type, String status) {
        return PostByIdEntity.builder().id(id).authorId(author).postType(type).status(status).visibility("PUBLIC")
                .textContent("caption of " + id).createdAt(T).build();
    }

    PostByAuthorEntity authorRow(UUID id, Instant at, String type) {
        return PostByAuthorEntity.builder().authorId(me).createdAt(at).postId(id).postType(type).build();
    }

    JsonNode wire(Object o) { return json.valueToTree(o); }

    // ── validation ───────────────────────────────────────────────────────────

    @Test void badFiltersAreInvalidRangeAndNothingIsRead() {
        for (ManageQueryService.ListRequest r : List.of(
                req(null, null, null, "relevant", null),                                // no "most engaged" here
                req("story", null, null, null, null),                                   // a story is not a comment
                req(null, "2026-12-02T00:00:00Z", "2026-12-01T00:00:00Z", null, null),  // from after to
                req(null, "yesterday", null, null, null),
                req(null, null, null, "sideways", null))) {
            AppException e = assertThrows(AppException.class, () -> svc.list(me, ActivityCategory.MY_COMMENTS, r));
            assertEquals("INVALID_RANGE", e.getErrorCode(), String.valueOf(r));
        }
        assertEquals("INVALID_RANGE", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_POSTS, req("comment", null, null, null, null))).getErrorCode());
        assertEquals("INVALID_RANGE", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_LIKES, req("story", null, null, null, null))).getErrorCode());
        verifyNoInteractions(postPages, commentPages, likePages, commentLikes);
    }

    @Test void aCursorOfAnotherUserOrAnotherFilterIsInvalidCursor() {
        ActivityCursor.Filters f = new ActivityCursor.Filters(ActivityCategory.MY_LIKES, null, null, null, false);
        String theirs = cursors.encode(other, f, new ActivityCursor.Position(T, UUID.randomUUID(), 1));
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_LIKES, req(null, null, null, null, theirs))).getErrorCode());
        String mine = cursors.encode(me, f, new ActivityCursor.Position(T, UUID.randomUUID(), 1));
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_LIKES, req("comment", null, null, null, mine))).getErrorCode());
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_COMMENTS, req(null, null, null, null, mine))).getErrorCode());
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_LIKES, req(null, null, null, null, "garbage"))).getErrorCode());
        verifyNoInteractions(likePages, commentLikes);
    }

    @Test void oldCategoriesAreNotServedHere() {
        assertEquals("NOT_FOUND", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.LIKES, req(null, null, null, null, null))).getErrorCode());
    }

    @Test void limitIsAtMostThirty() {
        assertEquals(30, ManageQueryService.limit(null));
        assertEquals(30, ManageQueryService.limit(500));
        assertEquals(1, ManageQueryService.limit(0));
        assertEquals(7, ManageQueryService.limit(7));
    }

    // ── Posts tab ────────────────────────────────────────────────────────────

    @Test void postsAreReadFromTheCallersPartitionOnlyAndCarryTheirFlags() {
        UUID okId = UUID.randomUUID(), heldId = UUID.randomUUID(), removedId = UUID.randomUUID(), goneId = UUID.randomUUID(),
                deletedId = UUID.randomUUID(), foreignId = UUID.randomUUID(), reelId = UUID.randomUUID();
        when(postPages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                authorRow(okId, T.plusSeconds(60), "TEXT"), authorRow(heldId, T.plusSeconds(50), "TEXT"),
                authorRow(removedId, T.plusSeconds(40), "EMBEDDED"), authorRow(goneId, T.plusSeconds(30), "TEXT"),
                authorRow(deletedId, T.plusSeconds(20), "TEXT"), authorRow(foreignId, T.plusSeconds(10), "TEXT"),
                authorRow(reelId, T, "REEL")));
        when(posts.findAllById(any())).thenReturn(List.of(
                post(okId, me, "TEXT", "PUBLISHED"), post(heldId, me, "TEXT", "PENDING_REVIEW"), post(removedId, me, "EMBEDDED", "REMOVED"),
                post(deletedId, me, "TEXT", "DELETED"), post(foreignId, other, "TEXT", "PUBLISHED"), post(reelId, me, "REEL", null)));

        JsonNode page = wire(svc.list(me, ActivityCategory.MY_POSTS, req(null, null, null, null, null)));
        JsonNode items = page.get("items");
        assertEquals(4, items.size(), "a purged row, a deleted post and a row of another author are dropped");
        assertEquals(okId.toString(), items.get(0).get("id").asText());
        assertEquals("posts", items.get(0).get("tab").asText());
        assertEquals("post", items.get(0).get("kind").asText());
        assertTrue(items.get(0).get("available").asBoolean());
        assertEquals("public", items.get(0).get("audience").asText());
        assertTrue(items.get(0).get("reviewState").isNull());
        assertTrue(items.get(0).get("canEdit").asBoolean());
        assertTrue(items.get(0).get("canChangeAudience").asBoolean());
        assertEquals("caption of " + okId, items.get(0).get("content").get("caption").asText());
        assertEquals("2026-12-20T10:01:00.000Z", items.get(0).get("at").asText());

        JsonNode held = items.get(1);                                         // E10: a held post stays visible to its owner
        assertEquals("under_review", held.get("reviewState").asText());
        assertFalse(held.get("canEdit").asBoolean(), "not editable while held");
        assertFalse(held.get("canChangeAudience").asBoolean());
        assertFalse(held.get("canDelete").asBoolean(), "the existing single-item rule refuses a delete of a held post");
        JsonNode removed = items.get(2);
        assertEquals("removed", removed.get("reviewState").asText());
        assertFalse(removed.get("canEdit").asBoolean());
        assertEquals("reel", items.get(3).get("kind").asText());
        assertTrue(page.get("nextCursor").isNull());
        verify(postPages, never()).pageDesc(eq(other), any(), any(), anyInt());
        verifyNoInteractions(likePages, commentPages);
    }

    @Test void typeReelUsesTheReelQueryAndTypePostDropsReels() {
        UUID reelId = UUID.randomUUID(), textId = UUID.randomUUID();
        when(postPages.reelsPageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(authorRow(reelId, T, "REEL")));
        when(posts.findAllById(any())).thenReturn(List.of(post(reelId, me, "REEL", "PUBLISHED"), post(textId, me, "TEXT", "PUBLISHED")));
        JsonNode reels = wire(svc.list(me, ActivityCategory.MY_POSTS, req("reel", null, null, null, null)));
        assertEquals(1, reels.get("items").size());
        assertEquals("reel", reels.get("items").get(0).get("kind").asText());
        verify(postPages, never()).pageDesc(any(), any(), any(), anyInt());
        verify(stories, never()).activeStories(any());

        when(postPages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(authorRow(reelId, T.plusSeconds(1), "REEL"), authorRow(textId, T, "TEXT")));
        JsonNode onlyPosts = wire(svc.list(me, ActivityCategory.MY_POSTS, req("post", null, null, null, null)));
        assertEquals(1, onlyPosts.get("items").size());
        assertEquals(textId.toString(), onlyPosts.get("items").get(0).get("id").asText());
        verify(stories, never()).activeStories(any());
    }

    @Test void storiesAreMergedUnderPostsAndExpiredOnesAreNot() {
        UUID postId = UUID.randomUUID(), live = UUID.randomUUID(), dead = UUID.randomUUID();
        when(postPages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(authorRow(postId, T.plusSeconds(100), "TEXT")));
        when(posts.findAllById(any())).thenReturn(List.of(post(postId, me, "TEXT", "PUBLISHED")));
        when(stories.activeStories(me)).thenReturn(List.of(
                StoryByAuthorEntity.builder().authorId(me).storyId(live).createdAt(T.plusSeconds(200)).visibility("PUBLIC").storyType("IMAGE")
                        .mediaUrl("https://m/s.jpg").textContent("story words").expiresAt(Instant.now().plusSeconds(3600)).build(),
                StoryByAuthorEntity.builder().authorId(me).storyId(dead).createdAt(T.plusSeconds(150)).expiresAt(Instant.now().minusSeconds(5)).build()));
        JsonNode items = wire(svc.list(me, ActivityCategory.MY_POSTS, req(null, null, null, null, null))).get("items");
        assertEquals(2, items.size());
        assertEquals("story", items.get(0).get("kind").asText(), "newest first across both sources");
        assertEquals(live.toString(), items.get(0).get("id").asText());
        assertFalse(items.get(0).get("canEdit").asBoolean());
        assertFalse(items.get(0).get("canChangeAudience").asBoolean());
        assertTrue(items.get(0).get("canDelete").asBoolean());
        assertFalse(items.get(0).get("content").get("expiresAt").isNull());
        assertEquals("https://m/s.jpg", items.get(0).get("content").get("thumbUrl").asText());
        assertEquals("post", items.get(1).get("kind").asText());
    }

    @Test void typeStoryReadsNoPostRows() {
        UUID live = UUID.randomUUID();
        when(stories.activeStories(me)).thenReturn(List.of(StoryByAuthorEntity.builder().authorId(me).storyId(live).createdAt(T)
                .storyType("VIDEO").mediaUrl("https://m/s.mp4").expiresAt(Instant.now().plusSeconds(60)).build()));
        JsonNode items = wire(svc.list(me, ActivityCategory.MY_POSTS, req("story", null, null, null, null))).get("items");
        assertEquals(1, items.size());
        assertTrue(items.get(0).get("content").get("thumbUrl").isNull(), "never a video file as a thumbnail");
        verifyNoInteractions(postPages);
    }

    @Test void aFullPageGivesACursorThatTheNextCallAccepts() {
        List<PostByAuthorEntity> rows = new ArrayList<>();
        List<PostByIdEntity> full = new ArrayList<>();
        for (int i = 0; i < 31; i++) {
            UUID id = new UUID(0, i + 1);
            rows.add(authorRow(id, T.minusSeconds(i), "TEXT"));
            full.add(post(id, me, "TEXT", "PUBLISHED"));
        }
        when(postPages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(rows);
        when(posts.findAllById(any())).thenReturn(full);
        JsonNode first = wire(svc.list(me, ActivityCategory.MY_POSTS, req(null, null, null, null, null)));
        assertEquals(30, first.get("items").size());
        String next = first.get("nextCursor").asText();
        assertFalse(next.isBlank());
        // the cursor is bound to the filters of the first call
        assertEquals("INVALID_CURSOR", assertThrows(AppException.class,
                () -> svc.list(me, ActivityCategory.MY_POSTS, req("reel", null, null, null, next))).getErrorCode());
        svc.list(me, ActivityCategory.MY_POSTS, req(null, null, null, null, next));
        verify(postPages).tiesDesc(eq(me), eq(rows.get(29).getCreatedAt()), eq(rows.get(29).getPostId()), anyInt());
    }

    @Test void ascendingUsesTheMirroredQueriesAndDatesAreHalfOpen() {
        svc.list(me, ActivityCategory.MY_POSTS, req(null, "2026-12-01T00:00:00Z", "2026-12-31T00:00:00Z", "asc", null));
        verify(postPages).pageAsc(me, Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-12-31T00:00:00Z"), 31);
        verify(postPages, never()).pageDesc(any(), any(), any(), anyInt());
    }

    // ── Comments tab ─────────────────────────────────────────────────────────

    CommentLookupEntity lookup(UUID id, UUID author, UUID post, UUID parent, boolean reply, String moderation) {
        return CommentLookupEntity.builder().commentId(id).authorId(author).postId(post).parentId(parent).reply(reply)
                .createdAt(T).moderationStatus(moderation).build();
    }

    @Test void commentsAreMyOwnLiveRowsWithTheirPostAndDeadRowsAreDroppedAndRepaired() {
        UUID okC = UUID.randomUUID(), okR = UUID.randomUUID(), gonePost = UUID.randomUUID(), goneC = UUID.randomUUID(),
                orphanReply = UUID.randomUUID(), p1 = UUID.randomUUID(), p2 = UUID.randomUUID(), parent = UUID.randomUUID(),
                heldC = UUID.randomUUID(), foreign = UUID.randomUUID();
        Instant t1 = T.plusSeconds(6), t2 = T.plusSeconds(5), t3 = T.plusSeconds(4), t4 = T.plusSeconds(3), t5 = T.plusSeconds(2), t6 = T.plusSeconds(1);
        when(commentPages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                row(okC, t1, p1, null, false), row(okR, t2, p1, parent, true), row(goneC, t3, p2, null, false),
                row(orphanReply, t4, p1, parent, true), row(heldC, t5, p1, null, false), row(foreign, t6, p1, null, false)));
        when(lookups.findAllById(any())).thenReturn(List.of(
                lookup(okC, me, p1, null, false, null), lookup(okR, me, p1, parent, true, "APPROVED"),
                lookup(orphanReply, me, p1, parent, true, null), lookup(heldC, me, p1, null, false, "IN_REVIEW"),
                lookup(foreign, other, p1, null, false, null), lookup(goneC, me, p2, null, false, null)));
        // comment rows: okC and heldC and goneC exist, the reply row of orphanReply does not (its parent was deleted), okR exists
        when(comments.findRow(any(), any(), eq(okC))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(okC).textContent("my words").build()));
        when(comments.findRow(any(), any(), eq(heldC))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(heldC).textContent("held words").build()));
        when(comments.findRow(any(), any(), eq(goneC))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(goneC).textContent("under a deleted post").build()));
        when(replies.findRow(any(), any(), eq(okR))).thenReturn(Optional.of(ReplyByCommentEntity.builder().replyId(okR).textContent("a reply").build()));
        when(replies.findRow(any(), any(), eq(orphanReply))).thenReturn(Optional.empty());
        ActivityDtos.Content content = new ActivityDtos.Content(p1.toString(), "post", "post caption", "https://t", 1.0, null,
                new ActivityDtos.Author(other.toString(), "Aso", "aso", false, null));
        when(resolver.resolve(eq(me), any())).thenReturn(Map.of(
                p1, new ActivityContentResolver.Resolved(null, content),
                p2, new ActivityContentResolver.Resolved(null, null)));

        JsonNode items = wire(svc.list(me, ActivityCategory.MY_COMMENTS, req(null, null, null, null, null))).get("items");
        assertEquals(4, items.size(), "orphan reply and the foreign row are dropped");
        assertEquals(okC.toString(), items.get(0).get("id").asText());
        assertEquals("comment", items.get(0).get("kind").asText());
        assertEquals("my words", items.get(0).get("comment").get("text").asText());
        assertEquals(p1.toString(), items.get(0).get("comment").get("postId").asText());
        assertTrue(items.get(0).get("comment").get("parentId").isNull());
        assertEquals("Aso", items.get(0).get("content").get("author").get("name").asText());
        assertTrue(items.get(0).get("reviewState").isNull());
        assertEquals("reply", items.get(1).get("kind").asText());
        assertEquals(parent.toString(), items.get(1).get("comment").get("parentId").asText());
        assertTrue(items.get(1).get("reviewState").isNull(), "APPROVED reads as cleared");

        JsonNode unavailable = items.get(2);                                  // its post is not servable: no post, no author, only my own text
        assertEquals(goneC.toString(), unavailable.get("id").asText());
        assertFalse(unavailable.get("available").asBoolean());
        assertEquals("under a deleted post", unavailable.get("comment").get("text").asText());
        assertFalse(unavailable.has("content"));
        assertFalse(unavailable.get("comment").has("postId"));

        assertEquals("under_review", items.get(3).get("reviewState").asText());
        verify(commentPages).deleteRow(me, T.plusSeconds(3), orphanReply);    // the page repaired the dead row
        verify(commentPages, never()).deleteRow(eq(me), any(), eq(foreign));
    }

    CommentByAuthorEntity row(UUID id, Instant at, UUID post, UUID parent, boolean reply) {
        return CommentByAuthorEntity.builder().authorId(me).createdAt(at).commentId(id).postId(post).parentId(parent).reply(reply).build();
    }

    @Test void commentTypeFilterUsesTheKindQueries() {
        svc.list(me, ActivityCategory.MY_COMMENTS, req("reply", null, null, null, null));
        verify(commentPages).pageDescKind(eq(me), eq(true), any(), any(), eq(31));
        svc.list(me, ActivityCategory.MY_COMMENTS, req("comment", null, null, "asc", null));
        verify(commentPages).pageAscKind(eq(me), eq(false), any(), any(), eq(31));
        verify(commentPages, never()).pageDesc(any(), any(), any(), anyInt());
    }

    // ── Likes tab ────────────────────────────────────────────────────────────

    @Test void likesMergePostAndCommentLikesByLikeTimeAndHideUnavailableTargets() {
        UUID livePost = UUID.randomUUID(), gonePost = UUID.randomUUID(), c1 = UUID.randomUUID(), cGone = UUID.randomUUID(), parentPost = UUID.randomUUID();
        when(likePages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                ReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(30)).postId(livePost).build(),
                ReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(10)).postId(gonePost).build()));
        when(commentLikes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(20)).commentId(c1).postId(parentPost).build(),
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(5)).commentId(cGone).postId(parentPost).build()));
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(c1, other, parentPost, null, false, null)));
        when(comments.findRow(any(), any(), eq(c1))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(c1).textContent("liked words").build()));
        ActivityDtos.Content live = new ActivityDtos.Content(livePost.toString(), "reel", "cap", "https://t", 0.5625, 15_000L, null);
        ActivityDtos.Content parent = new ActivityDtos.Content(parentPost.toString(), "post", "pc", null, null, null, null);
        PostByIdEntity raw = post(livePost, other, "REEL", "PUBLISHED");
        when(resolver.resolve(eq(me), any())).thenReturn(Map.of(
                livePost, new ActivityContentResolver.Resolved(raw, live),
                gonePost, new ActivityContentResolver.Resolved(post(gonePost, other, "TEXT", "DELETED"), null),
                parentPost, new ActivityContentResolver.Resolved(null, parent)));

        JsonNode items = wire(svc.list(me, ActivityCategory.MY_LIKES, req(null, null, null, null, null))).get("items");
        assertEquals(4, items.size());
        assertEquals(List.of("reel", "comment", "post", "comment"),
                List.of(items.get(0).get("kind").asText(), items.get(1).get("kind").asText(), items.get(2).get("kind").asText(), items.get(3).get("kind").asText()),
                "ordered by the time of the like, not the post's date");
        assertEquals("2026-12-20T10:00:30.000Z", items.get(0).get("at").asText());
        assertTrue(items.get(0).get("comment").isNull());
        assertEquals("liked words", items.get(1).get("comment").get("text").asText());
        assertEquals(parentPost.toString(), items.get(1).get("comment").get("postId").asText());
        assertEquals(parentPost.toString(), items.get(1).get("content").get("id").asText());
        JsonNode gone = items.get(2);
        assertFalse(gone.get("available").asBoolean());
        assertFalse(gone.has("content"), "no content for an unavailable like");
        assertFalse(gone.has("comment"));
        assertEquals(List.of("id", "tab", "kind", "at", "available"), iter(gone.fieldNames()));
        JsonNode goneComment = items.get(3);                                  // the comment itself is gone: still removable
        assertFalse(goneComment.get("available").asBoolean());
        assertEquals("comment", goneComment.get("kind").asText());
        assertEquals(cGone.toString(), goneComment.get("id").asText());
    }

    @Test void aLikedCommentThatModerationHoldsOrLimitsIsNeverShownToTheLiker() {
        UUID cHeld = UUID.randomUUID(), cLimited = UUID.randomUUID(), cOk = UUID.randomUUID(), cMineHeld = UUID.randomUUID(), p = UUID.randomUUID();
        when(commentLikes.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(4)).commentId(cHeld).postId(p).build(),
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(3)).commentId(cLimited).postId(p).build(),
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(2)).commentId(cOk).postId(p).build(),
                CommentReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(1)).commentId(cMineHeld).postId(p).build()));
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(cHeld, other, p, null, false, null), lookup(cLimited, other, p, null, false, null),
                lookup(cOk, other, p, null, false, null), lookup(cMineHeld, me, p, null, false, null)));
        when(comments.findRow(any(), any(), eq(cHeld))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(cHeld).textContent("held secret").moderationStatus("IN_REVIEW").build()));
        when(comments.findRow(any(), any(), eq(cLimited))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(cLimited).textContent("limited secret").limited(true).build()));
        when(comments.findRow(any(), any(), eq(cOk))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(cOk).textContent("fine").moderationStatus("APPROVED").build()));
        when(comments.findRow(any(), any(), eq(cMineHeld))).thenReturn(Optional.of(CommentByPostEntity.builder().commentId(cMineHeld).textContent("mine").moderationStatus("PENDING").build()));
        when(resolver.resolve(eq(me), any())).thenReturn(Map.of(p, new ActivityContentResolver.Resolved(null,
                new ActivityDtos.Content(p.toString(), "post", "pc", null, null, null, null))));
        JsonNode items = wire(svc.list(me, ActivityCategory.MY_LIKES, req("comment", null, null, null, null))).get("items");
        assertEquals(4, items.size());
        assertFalse(items.get(0).get("available").asBoolean());
        assertFalse(items.get(1).get("available").asBoolean());
        assertTrue(items.get(2).get("available").asBoolean());
        assertEquals("fine", items.get(2).get("comment").get("text").asText());
        assertTrue(items.get(3).get("available").asBoolean(), "my own held comment is still mine to see");
        assertFalse(items.toString().contains("secret"), "no held or limited text anywhere in the answer");
    }

    private static List<String> iter(Iterator<String> it) { List<String> l = new ArrayList<>(); it.forEachRemaining(l::add); return l; }

    @Test void likesTypeFilterPicksTheSources() {
        svc.list(me, ActivityCategory.MY_LIKES, req("comment", null, null, null, null));
        verify(commentLikes).pageDesc(eq(me), any(), any(), eq(31));
        verifyNoInteractions(likePages);

        UUID reelLike = UUID.randomUUID(), postLike = UUID.randomUUID();
        when(likePages.pageDesc(eq(me), any(), any(), anyInt())).thenReturn(List.of(
                ReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(2)).postId(reelLike).build(),
                ReactionByUserEntity.builder().userId(me).createdAt(T.plusSeconds(1)).postId(postLike).build()));
        when(resolver.resolve(eq(me), any())).thenReturn(Map.of(
                reelLike, new ActivityContentResolver.Resolved(post(reelLike, other, "REEL", "PUBLISHED"),
                        new ActivityDtos.Content(reelLike.toString(), "reel", null, null, null, null, null)),
                postLike, new ActivityContentResolver.Resolved(post(postLike, other, "TEXT", "PUBLISHED"),
                        new ActivityDtos.Content(postLike.toString(), "post", null, null, null, null, null))));
        JsonNode reels = wire(svc.list(me, ActivityCategory.MY_LIKES, req("reel", null, null, null, null))).get("items");
        assertEquals(1, reels.size());
        assertEquals(reelLike.toString(), reels.get(0).get("id").asText());
        verify(commentLikes, times(1)).pageDesc(any(), any(), any(), anyInt());   // only the earlier call: type=reel does not read comment likes
    }

    // ── counts ───────────────────────────────────────────────────────────────

    @Test void countsLeaveOutUnavailableItemsAndAreCached() {
        UUID p1 = UUID.randomUUID(), p2 = UUID.randomUUID(), p3 = UUID.randomUUID(), c1 = UUID.randomUUID(), c2 = UUID.randomUUID(), cp = UUID.randomUUID();
        when(postPages.newestIds(me, ManageQueryService.COUNT_CAP + 1)).thenReturn(List.of(authorRow(p1, T, "TEXT"), authorRow(p2, T, "TEXT"), authorRow(p3, T, "TEXT")));
        when(stories.activeStories(me)).thenReturn(List.of(StoryByAuthorEntity.builder().authorId(me).storyId(UUID.randomUUID()).createdAt(T)
                .expiresAt(Instant.now().plusSeconds(60)).build()));
        when(commentPages.newest(me, ManageQueryService.COUNT_CAP + 1)).thenReturn(List.of(row(c1, T, cp, null, false), row(c2, T, p2, null, false)));
        when(lookups.findAllById(any())).thenReturn(List.of(lookup(c1, me, cp, null, false, null), lookup(c2, me, p2, null, false, null)));
        when(likePages.newest(me, ManageQueryService.COUNT_CAP + 1)).thenReturn(List.of(
                ReactionByUserEntity.builder().userId(me).createdAt(T).postId(p1).build(),
                ReactionByUserEntity.builder().userId(me).createdAt(T).postId(p3).build()));
        when(commentLikes.newest(me, ManageQueryService.COUNT_CAP + 1)).thenReturn(List.of(
                CommentReactionByUserEntity.builder().userId(me).createdAt(T).commentId(c1).postId(cp).build()));
        when(resolver.availableIds(eq(me), any())).thenAnswer(i -> {
            Set<UUID> in = new HashSet<>((Collection<UUID>) i.getArgument(1));
            in.retainAll(Set.of(p1, cp));                                          // p2 and p3 are deleted, private or blocked
            return in;
        });
        ManageDtos.Summary s = svc.summary(me);
        assertEquals(4L, s.counts().get("posts"), "3 rows + 1 live story");
        assertEquals(1L, s.counts().get("comments"), "the comment under the unavailable post p2 is not counted");
        assertEquals(2L, s.counts().get("likes"), "like of p1 + like of a comment on cp; p3 is unavailable");
        assertEquals(10_000, s.countCap());
        verify(redis).cacheManageCounts(eq(me), any());
        verifyNoMoreInteractionsOfOtherUsers();
    }

    private void verifyNoMoreInteractionsOfOtherUsers() {
        verify(postPages, never()).newestIds(eq(other), anyInt());
        verify(commentPages, never()).newest(eq(other), anyInt());
        verify(likePages, never()).newest(eq(other), anyInt());
    }

    @Test void aCachedCountIsServedWithoutReadingAnything() {
        when(redis.cachedManageCounts(me)).thenReturn(Optional.of(new LinkedHashMap<>(Map.of("posts", 1L, "comments", 2L, "likes", 3L))));
        ManageDtos.Summary s = svc.summary(me);
        assertEquals(3L, s.counts().get("likes"));
        verifyNoInteractions(postPages, commentPages, likePages, commentLikes, resolver);
    }

    @Test void aCountIsCappedAtTenThousand() {
        List<PostByAuthorEntity> many = new ArrayList<>();
        for (int i = 0; i < 10_001; i++) many.add(authorRow(new UUID(0, i), T, "TEXT"));
        when(postPages.newestIds(me, ManageQueryService.COUNT_CAP + 1)).thenReturn(many);
        assertEquals(10_000L, svc.summary(me).counts().get("posts"));
    }

    @Test void reviewStateMapping() {
        assertNull(ManageQueryService.reviewStateOfPost("PUBLISHED"));
        assertNull(ManageQueryService.reviewStateOfPost(null));
        assertEquals("under_review", ManageQueryService.reviewStateOfPost("PENDING_REVIEW"));
        assertEquals("removed", ManageQueryService.reviewStateOfPost("REMOVED"));
        assertEquals("removed", ManageQueryService.reviewStateOfPost("REJECTED"));
        assertNull(ManageQueryService.reviewStateOfComment("APPROVED"));
        assertEquals("under_review", ManageQueryService.reviewStateOfComment("PENDING"));
        assertEquals("under_review", ManageQueryService.reviewStateOfComment("IN_REVIEW"));
        assertEquals("removed", ManageQueryService.reviewStateOfComment("REJECTED"));
        assertEquals("followers", ManageQueryService.audienceOf("FOLLOWERS_ONLY"));
        assertEquals("only_me", ManageQueryService.audienceOf("PRIVATE"));
        assertEquals("public", ManageQueryService.audienceOf(null));
    }
}
