package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.chat.dto.request.SendMessageRequest;
import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.service.ConversationService;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.CloseFriendRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryViewRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryRealtimePublisher;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.InsertOptions;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StoryEngagementServiceTest {

    @Mock StoryLookupRepository lookup;
    @Mock StoryReactionRepository reactions;
    @Mock StoryReplyRepository replies;
    @Mock StoryViewRepository views;
    @Mock(answer = org.mockito.Answers.RETURNS_DEEP_STUBS) CassandraOperations ops;
    @Mock CassandraStoryService storyService;
    @Mock StoryPlaybackService playback;
    @Mock UserFollowRepository follows;
    @Mock UserBlockRepository blocks;
    @Mock CloseFriendRepository closeFriends;
    @Mock ReelMetaStore people;
    @Mock RateLimiter rateLimiter;
    @Mock StoryRealtimePublisher realtime;
    @Mock ConversationService conversations;
    @Mock MessageService messages;

    StoryEngagementService svc;
    final UUID viewer = UUID.randomUUID(), author = UUID.randomUUID(), storyId = UUID.randomUUID(), conv = UUID.randomUUID();
    final Instant now = Instant.now();
    StoryLookupEntity meta;

    @BeforeEach
    void wire() {
        svc = new StoryEngagementService(lookup, reactions, replies, views, ops, storyService, playback, follows, blocks, closeFriends,
                people, rateLimiter, realtime, conversations, messages);
        meta = StoryLookupEntity.builder().storyId(storyId).authorId(author).createdAt(now.minusSeconds(100))
                .expiresAt(now.plusSeconds(3_600)).visibility("PUBLIC").build();
        when(lookup.findById(storyId)).thenReturn(Optional.of(meta));
        when(storyService.canViewStory(storyId, viewer)).thenReturn(true);
        when(blocks.findBlockedAmong(eq(viewer), anyCollection())).thenReturn(List.of());
        when(reactions.mine(anyCollection(), eq(viewer))).thenReturn(List.of());
        when(reactions.forStory(storyId)).thenReturn(List.of());
        ConversationResponse c = mock(ConversationResponse.class);
        when(c.id()).thenReturn(conv);
        when(conversations.createDirect(viewer, author)).thenReturn(c);
        MessageResponse m = mock(MessageResponse.class);
        when(m.messageId()).thenReturn(4242L);
        when(messages.send(eq(conv), eq(viewer), any(SendMessageRequest.class))).thenReturn(m);
    }

    // ── reactions ─────────────────────────────────────────────────────────

    @Test
    void aReactionIsStoredAndDeliveredToTheAuthorWithTheStoryMarker() {
        StoryDtos.ReactionResult r = svc.react(viewer, storyId, "heart");
        assertThat(r.reaction()).isEqualTo("HEART");
        verify(ops).insert(any(StoryReaction.class), any(InsertOptions.class));
        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(messages).send(eq(conv), eq(viewer), sent.capture());
        assertThat(sent.getValue().getBody()).endsWith("\n/stories/" + author + "/" + storyId);
        assertThat(sent.getValue().getClientNonce()).hasSizeLessThanOrEqualTo(64);
    }

    @Test
    void repeatingTheSameReactionDoesNotSpamTheAuthor() {
        when(reactions.mine(anyCollection(), eq(viewer))).thenReturn(List.of(StoryReaction.builder().reaction("FIRE").build()));
        svc.react(viewer, storyId, "FIRE");
        verify(messages, never()).send(any(), any(), any());
    }

    @Test
    void aChatFailureDoesNotUndoTheReaction() {
        when(conversations.createDirect(viewer, author)).thenThrow(new ForbiddenException("blocked"));
        assertThat(svc.react(viewer, storyId, "WOW").reaction()).isEqualTo("WOW");
    }

    @Test
    void unknownReactionsAreRejected() {
        assertThatThrownBy(() -> svc.react(viewer, storyId, "LOL")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.react(viewer, storyId, null)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void youCannotReactToYourOwnStoryOrOneYouCannotSee() {
        meta.setAuthorId(viewer);
        assertThatThrownBy(() -> svc.react(viewer, storyId, "HEART")).isInstanceOf(BadRequestException.class);
        meta.setAuthorId(author);
        when(storyService.canViewStory(storyId, viewer)).thenReturn(false);
        assertThatThrownBy(() -> svc.react(viewer, storyId, "HEART")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void blockedPeopleCannotReact() {
        when(blocks.findBlockedAmong(eq(viewer), anyCollection())).thenReturn(List.of(author));
        assertThatThrownBy(() -> svc.react(viewer, storyId, "HEART")).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void removingAReactionDeletesIt() {
        svc.unreact(viewer, storyId);
        verify(reactions).remove(storyId, viewer);
    }

    // ── reply policy ──────────────────────────────────────────────────────

    @Test
    void offBlocksEveryoneFriendsNeedsAFollowOrCloseFriendEveryoneAllows() {
        meta.setReplyPolicy("OFF");
        assertThatThrownBy(() -> svc.reply(viewer, storyId, "hi", null)).isInstanceOf(ForbiddenException.class);

        meta.setReplyPolicy("FRIENDS");
        when(follows.isFollowing(author, viewer)).thenReturn(false);
        when(closeFriends.find(author, viewer)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.reply(viewer, storyId, "hi", null)).isInstanceOf(ForbiddenException.class);

        when(follows.isFollowing(author, viewer)).thenReturn(true);
        assertThat(svc.reply(viewer, storyId, "hi", null).messageId()).isEqualTo(4242L);

        when(follows.isFollowing(author, viewer)).thenReturn(false);
        when(closeFriends.find(author, viewer)).thenReturn(Optional.of(mock(ak.dev.nibras.app.post.cassandra.entity.CloseFriendEntity.class)));
        assertThat(svc.reply(viewer, storyId, "again", null).conversationId()).isEqualTo(conv);

        meta.setReplyPolicy(null);                                                         // null reads as EVERYONE
        assertThat(svc.reply(viewer, storyId, "open", null).messageId()).isEqualTo(4242L);
    }

    @Test
    void aReplyIsADirectMessageWithTheStoryMarkerAndIsRecorded() {
        StoryDtos.ReplyResult r = svc.reply(viewer, storyId, "  Great photo!  ", "my-nonce");
        assertThat(r.conversationId()).isEqualTo(conv);
        ArgumentCaptor<SendMessageRequest> sent = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(messages).send(eq(conv), eq(viewer), sent.capture());
        assertThat(sent.getValue().getBody()).isEqualTo("Great photo!\n/stories/" + author + "/" + storyId);
        assertThat(sent.getValue().getClientNonce()).isEqualTo("sr-my-nonce");            // reused on a retry: one message
        verify(ops).insert(any(StoryReply.class), any(InsertOptions.class));
    }

    @Test
    void emptyAndTooLongRepliesAreRejected() {
        assertThatThrownBy(() -> svc.reply(viewer, storyId, "   ", null)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.reply(viewer, storyId, "x".repeat(1_001), null)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void theDefaultNonceIsStableForTheSameReply() {
        assertThat(StoryEngagementService.nonce("reply", storyId, viewer, "hi")).isEqualTo(StoryEngagementService.nonce("reply", storyId, viewer, "hi"))
                .hasSize(40);
        assertThat(StoryEngagementService.nonce("reply", storyId, viewer, "hi")).isNotEqualTo(StoryEngagementService.nonce("reply", storyId, viewer, "ho"));
    }

    // ── owner tools ───────────────────────────────────────────────────────

    @Test
    void viewersAndInsightsAreForTheOwnerOnly() {
        assertThatThrownBy(() -> svc.viewers(viewer, storyId, 30, null, null)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.insights(viewer, storyId)).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.patch(viewer, storyId, new StoryDtos.PatchRequest("PUBLIC", null, null))).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> svc.viewers(null, storyId, 30, null, null)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void viewersArePagedWithACursorAndShowReactionsAndReplies() {
        UUID v1 = UUID.randomUUID(), v2 = UUID.randomUUID(), v3 = UUID.randomUUID();
        Instant t1 = now.minusSeconds(10), t2 = now.minusSeconds(20), t3 = now.minusSeconds(30);
        when(views.recent(eq(storyId), anyInt())).thenReturn(List.of(
                StoryViewEntity.builder().storyId(storyId).viewerId(v1).viewedAt(t1).build(),
                StoryViewEntity.builder().storyId(storyId).viewerId(v2).viewedAt(t2).build(),
                StoryViewEntity.builder().storyId(storyId).viewerId(v3).viewedAt(t3).build()));
        when(views.countFor(storyId)).thenReturn(3L);
        when(people.people(anyCollection())).thenReturn(Map.of(
                v1, new ReelMetaStore.Person(v1, "sara", "Sara", null, false, false, true),
                v2, new ReelMetaStore.Person(v2, "omar", "Omar", null, false, false, true),
                v3, new ReelMetaStore.Person(v3, "lana", "Lana", null, false, false, true)));
        when(reactions.forStory(storyId)).thenReturn(List.of(StoryReaction.builder().userId(v1).reaction("FIRE").build()));
        when(replies.forStory(storyId)).thenReturn(List.of(StoryReply.builder().userId(v2).build()));
        meta.setAuthorId(author);

        StoryDtos.Viewers page = svc.viewers(author, storyId, 2, null, null);

        assertThat(page.count()).isEqualTo(3);
        assertThat(page.items()).extracting(StoryDtos.Viewer::handle).containsExactly("sara", "omar");
        assertThat(page.items().get(0).reaction()).isEqualTo("FIRE");
        assertThat(page.items().get(1).replied()).isTrue();
        assertThat(page.nextCursor()).isEqualTo(String.valueOf(t2.toEpochMilli()));       // continue after the last one shown

        StoryDtos.Viewers found = svc.viewers(author, storyId, 30, null, "LAN");           // search is case-insensitive
        assertThat(found.items()).extracting(StoryDtos.Viewer::handle).containsExactly("lana");
        assertThat(found.nextCursor()).isNull();
    }

    @Test
    void insightsSumTheReactions() {
        when(views.countFor(storyId)).thenReturn(10L);
        when(reactions.forStory(storyId)).thenReturn(List.of(
                StoryReaction.builder().reaction("HEART").build(), StoryReaction.builder().reaction("HEART").build(),
                StoryReaction.builder().reaction("FIRE").build()));
        when(replies.forStory(storyId)).thenReturn(List.of(StoryReply.builder().build()));
        StoryDtos.Insights i = svc.insights(author, storyId);
        assertThat(i.views()).isEqualTo(10);
        assertThat(i.reactions()).isEqualTo(3);
        assertThat(i.reactionBreakdown()).containsEntry("HEART", 2L).containsEntry("FIRE", 1L);
        assertThat(i.replies()).isEqualTo(1);
        assertThat(i.expiresAt()).isEqualTo(meta.getExpiresAt());
    }

    @Test
    void patchValidatesAndKeepsTheStoryLifetime() {
        assertThatThrownBy(() -> svc.patch(author, storyId, new StoryDtos.PatchRequest("EVERYONE_ON_EARTH", null, null))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.patch(author, storyId, new StoryDtos.PatchRequest(null, "SOMETIMES", null))).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.patch(author, storyId, new StoryDtos.PatchRequest(null, null, null))).isInstanceOf(BadRequestException.class);

        StoryByAuthorEntity row = StoryByAuthorEntity.builder().authorId(author).storyId(storyId).build();
        when(storyService.activeStoriesFor(author, author)).thenReturn(List.of(row));
        svc.patch(author, storyId, new StoryDtos.PatchRequest("close_friends", "friends", false));

        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(ops.getCqlOperations()).execute(startsWith("UPDATE stories_by_author USING TTL ? SET visibility = ?, reply_policy = ?, allow_save = ? WHERE"), args.capture());
        Object[] a = args.getValue();
        assertThat((Integer) a[0]).isBetween(3_500, 3_601);                                // the remaining lifetime, not a fresh 24 h
        assertThat(a[1]).isEqualTo("CLOSE_FRIENDS");
        assertThat(a[2]).isEqualTo("FRIENDS");
        assertThat(a[3]).isEqualTo(false);
        verify(ops.getCqlOperations()).execute(startsWith("UPDATE story_lookup USING TTL ? SET visibility = ?"), any(Object[].class));
    }

    @Test
    void patchTouchesOnlyTheFieldsGiven() {
        when(storyService.activeStoriesFor(author, author)).thenReturn(List.of(StoryByAuthorEntity.builder().authorId(author).storyId(storyId).build()));
        svc.patch(author, storyId, new StoryDtos.PatchRequest(null, "OFF", null));
        verify(ops.getCqlOperations(), org.mockito.Mockito.times(2)).execute(contains("SET reply_policy = ? WHERE"), any(Object[].class));   // story row + lookup row
    }
}
