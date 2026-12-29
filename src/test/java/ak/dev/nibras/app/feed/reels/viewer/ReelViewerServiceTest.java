package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.feed.FeedActions;
import ak.dev.nibras.app.feed.ranking.CommentOrdering;
import ak.dev.nibras.app.feed.reels.ReelDtos.*;
import ak.dev.nibras.app.feed.reels.ReelEngineService;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.*;
import ak.dev.nibras.app.feed.social.FeedSignals;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostCounterRepository;
import ak.dev.nibras.app.post.cassandra.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Action rules of the Reels viewer (spec §5, §7, §8, §9.2) with every collaborator mocked. */
@SuppressWarnings("unchecked")
class ReelViewerServiceTest {

    final UUID viewer = UUID.randomUUID();
    final UUID creator = UUID.randomUUID();
    final UUID reel = UUID.randomUUID();

    ReelEngineService engine = mock(ReelEngineService.class);
    ReelMetaStore meta = mock(ReelMetaStore.class);
    ReelViewerProperties props = new ReelViewerProperties();
    CassandraReactionService reactions = mock(CassandraReactionService.class);
    CassandraSaveService saves = mock(CassandraSaveService.class);
    CassandraShareService shares = mock(CassandraShareService.class);
    CassandraCommentService comments = mock(CassandraCommentService.class);
    CassandraPostService posts = mock(CassandraPostService.class);
    CommentLookupRepository lookup = mock(CommentLookupRepository.class);
    PostCounterRepository counters = mock(PostCounterRepository.class);
    PostHydrator hydrator = mock(PostHydrator.class);
    FeedSignals signals = mock(FeedSignals.class);
    MessageService chat = mock(MessageService.class);
    RateLimiter limiter = mock(RateLimiter.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> ops = mock(ValueOperations.class);
    Map<String, String> redisData = new HashMap<>();
    ReelViewerService svc;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> redisData.get(i.getArgument(0, String.class)));
        doAnswer(i -> { redisData.put(i.getArgument(0), i.getArgument(1)); return null; })
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        ObjectProvider<FeedActions> fa = mock(ObjectProvider.class);
        ObjectProvider<MessageService> mp = mock(ObjectProvider.class);
        when(mp.getIfAvailable()).thenReturn(chat);
        ObjectMapper om = new ObjectMapper().registerModule(new JavaTimeModule());
        svc = new ReelViewerService(engine, meta, props, reactions, saves, shares, comments, posts,
                mock(CommentOrdering.class), mock(CommentByPostRepository.class), lookup, counters, hydrator, signals,
                fa, mp, limiter, redis, om, mock(NamedParameterJdbcTemplate.class));
        when(counters.findByPostId(any())).thenReturn(Optional.empty());
        PostByIdEntity p = new PostByIdEntity();
        p.setId(reel); p.setAuthorId(creator); p.setPostType("REEL"); p.setStatus("PUBLISHED");
        when(posts.getById(reel)).thenReturn(p);
    }

    private void visible() {
        ReelCard c = new ReelCard(reel, new Creator(creator, "C", null, false), new Video(null, null, 0, null),
                List.of(), null, "t", new Counts(0, 0, 0), false, false, null, List.of(), Instant.now());
        when(engine.single(any(), eq(reel))).thenReturn(Optional.of(c));
    }

    @Test
    void hiddenReelsAnswerReelUnavailable() {
        when(engine.single(any(), eq(reel))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.like(viewer, reel, true)).isInstanceOf(ReelViewerException.class)
                .hasFieldOrPropertyWithValue("errorCode", "REEL_UNAVAILABLE");
        verifyNoInteractions(reactions);
    }

    @Test
    void unlikeClearsTheFiredHeartSoTheNextLikeIsAPlainHeart() {
        visible();
        ak.dev.nibras.app.feed.store.ReactionTypeStore types = mock(ak.dev.nibras.app.feed.store.ReactionTypeStore.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> tp = mock(ObjectProvider.class);
        when(tp.getIfAvailable()).thenReturn(types);
        svc.setReactionTypes(tp);

        svc.like(viewer, reel, true);
        verify(types, never()).clear(any(), any());          // a like keeps whatever type the viewer chose
        svc.like(viewer, reel, false);
        verify(reactions).removePostReaction(reel, viewer);
        verify(types).clear(reel, viewer);
    }

    @Test
    void unlikeStillWorksWhenTheTypeStoreFails() {
        visible();
        ak.dev.nibras.app.feed.store.ReactionTypeStore types = mock(ak.dev.nibras.app.feed.store.ReactionTypeStore.class);
        doThrow(new RuntimeException("db down")).when(types).clear(any(), any());
        @SuppressWarnings("unchecked")
        ObjectProvider<ak.dev.nibras.app.feed.store.ReactionTypeStore> tp = mock(ObjectProvider.class);
        when(tp.getIfAvailable()).thenReturn(types);
        svc.setReactionTypes(tp);

        LikeResult r = svc.like(viewer, reel, false);
        assertThat(r.liked()).isFalse();
        verify(reactions).removePostReaction(reel, viewer);
    }

    @Test
    void likeIsIdempotentStateNotAToggle() {
        visible();
        when(reactions.hasUserReacted(reel, viewer)).thenReturn(true);
        LikeResult a = svc.like(viewer, reel, true);
        LikeResult b = svc.like(viewer, reel, true);
        assertThat(a.liked()).isTrue();
        assertThat(b.liked()).isTrue();
        verify(reactions, times(2)).addPostReaction(reel, viewer);   // the LWT insert makes the second a no-op
        verify(reactions, never()).togglePostReaction(any(), any());
        verify(limiter, times(2)).check(eq("reel-action"), eq(viewer), anyInt(), any());
    }

    @Test
    void saveOnlyActsWhenTheStateDiffers() {
        visible();
        when(saves.isSaved(reel, viewer)).thenReturn(true);
        svc.save(viewer, reel, true, "Recipes");
        verify(saves, never()).toggleSave(any(), any(), any());
        when(saves.isSaved(reel, viewer)).thenReturn(false);
        svc.save(viewer, reel, true, "Recipes");
        verify(saves).toggleSave(reel, viewer, "Recipes");
    }

    @Test
    void repostKeepsTheOriginalAuthorAndIsRefusedWhenDisabledOrOwn() {
        visible();
        when(meta.one(reel)).thenReturn(Optional.empty());
        when(meta.repost(reel, viewer, creator)).thenReturn(true);
        svc.repost(viewer, reel, true);
        verify(meta).repost(reel, viewer, creator);                  // the reel's author is recorded, never the reposter
        verify(signals).shared(viewer, reel, false);
        assertThatThrownBy(() -> svc.repost(creator, reel, true)).hasFieldOrPropertyWithValue("errorCode", "REPOST_OWN");
        props.getRepost().setEnabled(false);
        assertThatThrownBy(() -> svc.repost(viewer, reel, true)).hasFieldOrPropertyWithValue("errorCode", "REPOST_DISABLED");
    }

    @Test
    void shareToChatWithAnIdempotencyKeySendsOnce() throws Exception {
        visible();
        when(meta.one(reel)).thenReturn(Optional.empty());
        UUID conv = UUID.randomUUID();
        ShareRequest req = new ShareRequest("CHAT", List.of(conv), "look");
        ShareResult first = svc.share(viewer, reel, req, "key-1");
        ShareResult again = svc.share(viewer, reel, req, "key-1");
        assertThat(first.sent()).containsExactly(conv);
        assertThat(again.sent()).containsExactly(conv);
        assertThat(first.link()).endsWith("/reels/" + reel);
        verify(chat, times(1)).send(eq(conv), eq(viewer), any());
        verify(shares, times(1)).recordShare(reel, viewer, null);
    }

    @Test
    void shareRefusesTooManyChatsAndUnknownTargets() {
        visible();
        when(meta.one(reel)).thenReturn(Optional.empty());
        List<UUID> six = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> svc.share(viewer, reel, new ShareRequest("CHAT", six, null), null))
                .hasFieldOrPropertyWithValue("errorCode", "SHARE_TOO_MANY_TARGETS");
        assertThatThrownBy(() -> svc.share(viewer, reel, new ShareRequest("FAX", null, null), null))
                .hasFieldOrPropertyWithValue("errorCode", "SHARE_TARGET_INVALID");
    }

    @Test
    void commentsOffAndRestrictedWordsAreEnforced() {
        visible();
        ReelMetaStore.Meta off = new ReelMetaStore.Meta(reel, creator, null, null, null, null, false, "OFF", true, false, List.of(), null, null, null);
        when(meta.one(reel)).thenReturn(Optional.of(off));
        assertThatThrownBy(() -> svc.addComment(viewer, reel, new CommentRequest("hi", null), null))
                .hasFieldOrPropertyWithValue("errorCode", "COMMENTS_OFF");
        ReelMetaStore.Meta words = new ReelMetaStore.Meta(reel, creator, null, null, null, null, false, "EVERYONE", true, false, List.of("spam"), null, null, null);
        when(meta.one(reel)).thenReturn(Optional.of(words));
        assertThatThrownBy(() -> svc.addComment(viewer, reel, new CommentRequest("pure SPAM", null), null))
                .hasFieldOrPropertyWithValue("errorCode", "COMMENT_RESTRICTED");
        verifyNoInteractions(comments);
    }

    @Test
    void commentEditsCloseAfterTheWindow() {
        UUID cid = UUID.randomUUID();
        CommentLookupEntity look = new CommentLookupEntity();
        look.setCommentId(cid); look.setPostId(reel); look.setAuthorId(viewer);
        look.setCreatedAt(Instant.now().minus(Duration.ofMinutes(16)));
        when(lookup.findById(cid)).thenReturn(Optional.of(look));
        assertThatThrownBy(() -> svc.editComment(viewer, reel, cid, new CommentEdit("x")))
                .hasFieldOrPropertyWithValue("errorCode", "EDIT_WINDOW_CLOSED");
        look.setCreatedAt(Instant.now().minus(Duration.ofMinutes(2)));
        svc.editComment(viewer, reel, cid, new CommentEdit("fixed"));
        verify(comments).editComment(cid, viewer, "fixed");
    }

    @Test
    void theCreatorMayDeleteAnyCommentOthersOnlyTheirOwn() {
        UUID cid = UUID.randomUUID(), someone = UUID.randomUUID();
        CommentLookupEntity look = new CommentLookupEntity();
        look.setCommentId(cid); look.setPostId(reel); look.setAuthorId(someone);
        when(lookup.findById(cid)).thenReturn(Optional.of(look));
        when(meta.one(reel)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.deleteComment(viewer, reel, cid)).hasFieldOrPropertyWithValue("errorCode", "NOT_COMMENT_AUTHOR");
        svc.deleteComment(creator, reel, cid);
        verify(comments).deleteComment(cid, someone);
    }

    @Test
    void creatorToolsAndInsightsAreOwnerOnly() {
        assertThatThrownBy(() -> svc.insights(viewer, reel)).hasFieldOrPropertyWithValue("errorCode", "NOT_REEL_OWNER");
        assertThatThrownBy(() -> svc.patch(viewer, reel, new ReelPatch("x", null, null, null, null)))
                .hasFieldOrPropertyWithValue("errorCode", "NOT_REEL_OWNER");
        assertThatThrownBy(() -> svc.delete(viewer, reel)).hasFieldOrPropertyWithValue("errorCode", "NOT_REEL_OWNER");
        verify(posts, never()).deletePost(any(), any());
    }

    @Test
    void editingTheCaptionMarksEditedButNeverMovesPublishedAt() {
        visible();
        svc.patch(creator, reel, new ReelPatch("new caption", null, null, null, null));
        verify(posts).editPost(eq(reel), eq(creator), any());
        verify(meta).markEdited(eq(reel), eq(creator), any());
        verify(meta, never()).markPublished(any(), any(), any());
    }

    @Test
    void pinningIsCappedAtThree() {
        when(meta.one(reel)).thenReturn(Optional.empty());
        List<UUID> pinned = List.of(pinnedReel("PUBLISHED"), pinnedReel("PUBLISHED"), pinnedReel("PUBLISHED"));
        when(meta.pinnedOf(creator)).thenReturn(pinned);
        assertThatThrownBy(() -> svc.pin(creator, reel, true)).hasFieldOrPropertyWithValue("errorCode", "PIN_LIMIT");
        verify(meta, never()).setPinned(any(), any(), anyBoolean());
    }

    @Test
    void aPinOfADeletedReelDoesNotHoldASlot() {
        // pinnedOf already skips archived reels; a reel deleted through the posts endpoint keeps its reel_meta pin.
        when(meta.one(reel)).thenReturn(Optional.empty());
        List<UUID> pinned = List.of(pinnedReel("PUBLISHED"), pinnedReel("PUBLISHED"), pinnedReel("DELETED"));
        when(meta.pinnedOf(creator)).thenReturn(pinned);
        svc.pin(creator, reel, true);
        verify(meta).setPinned(reel, creator, true);
    }

    private UUID pinnedReel(String status) {
        UUID id = UUID.randomUUID();
        PostByIdEntity p = new PostByIdEntity();
        p.setId(id); p.setAuthorId(creator); p.setPostType("REEL"); p.setStatus(status);
        when(posts.getById(id)).thenReturn(p);
        return id;
    }

    @Test
    void anEditCannotSlipARestrictedWordPastTheCreatorsFilter() {
        UUID cid = UUID.randomUUID();
        CommentLookupEntity look = new CommentLookupEntity();
        look.setCommentId(cid); look.setPostId(reel); look.setAuthorId(viewer); look.setCreatedAt(Instant.now());
        when(lookup.findById(cid)).thenReturn(Optional.of(look));
        ReelMetaStore.Meta words = new ReelMetaStore.Meta(reel, creator, null, null, null, null, false, "EVERYONE", true, false, List.of("spam"), null, null, null);
        when(meta.one(reel)).thenReturn(Optional.of(words));
        assertThatThrownBy(() -> svc.editComment(viewer, reel, cid, new CommentEdit("pure SPAM")))
                .hasFieldOrPropertyWithValue("errorCode", "COMMENT_RESTRICTED");
        verify(comments, never()).editComment(any(), any(), any());
        svc.editComment(viewer, reel, cid, new CommentEdit("all good"));
        verify(comments).editComment(cid, viewer, "all good");
    }

    @Test
    void commentPermissionValuesAreValidated() {
        visible();
        assertThatThrownBy(() -> svc.patch(creator, reel, new ReelPatch(null, null, null, new PermissionsPatch("SOMETIMES", null, null), null)))
                .hasFieldOrPropertyWithValue("errorCode", "PERMISSION_INVALID");
    }

    // ── edit / delete own posts: the reel goes through the same rules as any post ──────────────────────────────────

    @Test
    void aCaptionAndACoverTravelInOneEditWithTheIfMatchVersion() {
        visible();
        svc.patch(creator, reel, new ReelPatch("new caption", "/api/v1/media/c/mine.webp", null, null, null), 7L);
        var cmd = org.mockito.ArgumentCaptor.forClass(CassandraPostService.EditPostCommand.class);
        verify(posts, times(1)).editPost(eq(reel), eq(creator), cmd.capture());
        assertThat(cmd.getValue().textContent()).isEqualTo("new caption");
        assertThat(cmd.getValue().coverUrl()).isEqualTo("/api/v1/media/c/mine.webp");
        assertThat(cmd.getValue().expectedVersion()).isEqualTo(7L);
        // the cover is validated (an asset the creator owns) inside the post edit, never by a bare https:// prefix here
        verify(meta, never()).updateSettings(eq(reel), eq(creator), eq("/api/v1/media/c/mine.webp"), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aReelModeratorsHoldCannotBeEditedByItsCreator() {
        PostByIdEntity held = posts.getById(reel);
        held.setStatus("PENDING_REVIEW");
        assertThatThrownBy(() -> svc.patch(creator, reel, new ReelPatch("x", null, null, null, null)))
                .isInstanceOf(ak.dev.nibras.app.common.exception.ForbiddenException.class);
        verify(posts, never()).editPost(any(), any(), any());
    }

    @Test
    void editsAreRateLimitedPerAccount() {
        visible();
        svc.patch(creator, reel, new ReelPatch("x", null, null, null, null));
        verify(limiter).check(eq("post-edit"), eq(creator), eq(30), any(Duration.class));
    }

    @Test
    void deletingAReelIsTheSoftDeleteAndRepeatsAreFine() {
        when(posts.deletePost(reel, creator)).thenReturn(CassandraPostService.DeleteOutcome.DELETED)
                .thenReturn(CassandraPostService.DeleteOutcome.ALREADY_DELETED);
        svc.delete(creator, reel);
        PostByIdEntity gone = posts.getById(reel);
        gone.setStatus("DELETED");
        svc.delete(creator, reel);                                     // the creator of an already deleted reel: no 404
        verify(posts, times(2)).deletePost(reel, creator);
        verify(meta, never()).delete(any());                           // reel_meta stays until the purge, so a restore loses nothing
        verify(limiter, times(2)).check(eq("post-delete"), eq(creator), eq(30), any(Duration.class));
    }

    @Test
    void aStrangerOrAGuestCannotDeleteAReel() {
        assertThatThrownBy(() -> svc.delete(viewer, reel)).hasFieldOrPropertyWithValue("errorCode", "NOT_REEL_OWNER");
        assertThatThrownBy(() -> svc.delete(null, reel)).hasFieldOrPropertyWithValue("errorCode", "AUTH_REQUIRED");
        verify(posts, never()).deletePost(any(), any());
    }

    @Test
    void anUnknownReelAnswersUnavailable() {
        UUID unknown = UUID.randomUUID();
        assertThatThrownBy(() -> svc.delete(creator, unknown)).hasFieldOrPropertyWithValue("errorCode", "REEL_UNAVAILABLE");
    }
}
