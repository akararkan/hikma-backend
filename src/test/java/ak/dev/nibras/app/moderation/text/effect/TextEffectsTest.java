package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.job.TextItemRelease;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.entity.CommentLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.ReplyByCommentEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentLookupRepository;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.repository.ReplyByCommentRepository;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import ak.dev.nibras.app.user.entity.UserProfile;
import ak.dev.nibras.app.user.repository.UserProfileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a decision does to the item itself (text moderation v2, wave B): a rescan RAISES (limit sets the flag; hold, block and escalate hide), never
 * lowers, never touches an item that is gone or already hidden; an overturn lifts exactly what was done. One test per kind of item, over mocks.
 */
@SuppressWarnings("unchecked")
class TextEffectsTest {

    private static TextModerationService.Verdict v(String action) {
        return new TextModerationService.Verdict(action, UUID.randomUUID(), "mod." + action, true, false, true, false, true, "caption", "en", "enforce", null);
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    // ───────────── post ─────────────

    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final PostSearchService search = mock(PostSearchService.class);
    final GuestVisibilityChangedPublisher guest = mock(GuestVisibilityChangedPublisher.class);
    final PostTextEffect postEffect = new PostTextEffect(posts, search, provider(null), provider(guest), provider(null));
    final UUID postId = UUID.randomUUID(), author = UUID.randomUUID();

    private PostByIdEntity post(String status, Boolean limited) {
        PostByIdEntity p = PostByIdEntity.builder().id(postId).authorId(author).status(status).textContent("hello there").limited(limited).createdAt(Instant.now()).build();
        when(posts.findById(postId)).thenReturn(Optional.of(p));
        return p;
    }

    @Test
    void aLateLimitMarksAPostLimitedAndTellsGuestsAndSearch() {
        post("PUBLISHED", null);
        postEffect.raise("POST", postId.toString(), v("limit"));
        verify(posts).setLimited(postId, Boolean.TRUE);
        verify(guest).postVisibilityChanged(postId);
        verify(search).indexAsync(any());
        verify(posts, never()).setStatus(any(), anyString());
    }

    @Test
    void aLimitIsNotWrittenTwiceAndAnAllowedOrNudgedPostIsNotTouched() {
        post("PUBLISHED", Boolean.TRUE);
        postEffect.raise("POST", postId.toString(), v("limit"));
        post("PUBLISHED", null);
        postEffect.raise("POST", postId.toString(), v("allow"));
        postEffect.raise("POST", postId.toString(), v("nudge"));
        verify(posts, never()).setLimited(any(), any());
        verify(posts, never()).setStatus(any(), anyString());
    }

    @Test
    void aLateHoldTakesAPublishedPostBackToPendingReviewAndOutOfSearch() {
        post("PUBLISHED", null);
        postEffect.raise("POST", postId.toString(), v("hold"));
        verify(posts).setStatus(postId, "PENDING_REVIEW");
        verify(search).deleteAsync(postId);
        verify(guest).postVisibilityChanged(postId);
    }

    @Test
    void aBlockOrEscalationRejectsItAndANonPublishedPostIsLeftAsItIs() {
        post("PUBLISHED", null);
        postEffect.raise("POST", postId.toString(), v("escalate"));
        verify(posts).setStatus(postId, "REJECTED");
        post("PENDING_REVIEW", null);
        postEffect.raise("POST", postId.toString(), v("hold"));
        post("DELETED", null);
        postEffect.raise("POST", postId.toString(), v("block"));
        verify(posts, never()).setStatus(postId, "PENDING_REVIEW");
        assertThat(postEffect.load("POST", postId.toString())).as("a deleted post has nothing to read").isEmpty();
    }

    @Test
    void anOverturnedLimitClearsTheFlagAndALateHoldIsPublishedAgain() {
        post("PUBLISHED", Boolean.TRUE);
        postEffect.release("POST", postId.toString(), "limit");
        verify(posts).setLimited(postId, null);
        post("PENDING_REVIEW", null);
        postEffect.release("POST", postId.toString(), "hold");
        verify(posts).setStatus(postId, "PUBLISHED");
        post("PUBLISHED", null);
        postEffect.release("POST", postId.toString(), "limit");
        verify(posts, never()).setStatus(postId, "REJECTED");
    }

    @Test
    void thePostSourceReadsTheCurrentCaptionAndPlaceAndSound() {
        PostByIdEntity p = post("PUBLISHED", null);
        p.setLocationName("somewhere");
        RescanSource.Item item = postEffect.load("POST", postId.toString()).orElseThrow();
        assertThat(item.submission().textFields()).extracting(f -> f.name()).containsExactly("body", "location");
        assertThat(item.reply()).isFalse();
        assertThat(postEffect.load("POST", "not-a-uuid")).isEmpty();
        assertThat(postEffect.supports("POST")).isTrue();
        assertThat(postEffect.supports("CHAT_MESSAGE")).isFalse();
    }

    // ───────────── comment / reply ─────────────

    final CommentLookupRepository lookup = mock(CommentLookupRepository.class);
    final CommentByPostRepository comments = mock(CommentByPostRepository.class);
    final ReplyByCommentRepository replies = mock(ReplyByCommentRepository.class);
    final CommentTextEffect commentEffect = new CommentTextEffect(lookup, comments, replies, provider(guest));
    final UUID commentId = UUID.randomUUID(), parentId = UUID.randomUUID();
    final Instant at = Instant.parse("2026-12-29T10:00:00Z");

    private CommentLookupEntity lookupRow(boolean reply, String status, Boolean limited) {
        CommentLookupEntity m = CommentLookupEntity.builder().commentId(commentId).postId(postId).parentId(reply ? parentId : null).authorId(author).createdAt(at)
                .reply(reply).moderationStatus(status).limited(limited).build();
        when(lookup.findById(commentId)).thenReturn(Optional.of(m));
        return m;
    }

    @Test
    void aLateLimitOnACommentWritesTheRowAndItsLookupAndAReplyUsesItsOwnTable() {
        lookupRow(false, null, null);
        commentEffect.raise("POST_COMMENT", commentId.toString(), v("limit"));
        verify(comments).setLimited(postId, at, commentId, Boolean.TRUE);
        verify(lookup).setLimited(commentId, Boolean.TRUE);
        verify(guest).postVisibilityChanged(postId);
        lookupRow(true, null, null);
        commentEffect.raise("POST_COMMENT", commentId.toString(), v("limit"));
        verify(replies).setLimited(parentId, at, commentId, Boolean.TRUE);
    }

    @Test
    void aLateHoldHidesACommentWithTheExistingStatusAndNeverHidesTwice() {
        lookupRow(false, null, null);
        commentEffect.raise("POST_COMMENT", commentId.toString(), v("hold"));
        verify(comments).setModerationStatus(postId, at, commentId, "IN_REVIEW");
        verify(lookup).setModerationStatus(commentId, "IN_REVIEW");
        lookupRow(false, "REJECTED", null);
        commentEffect.raise("POST_COMMENT", commentId.toString(), v("block"));
        verify(comments, org.mockito.Mockito.times(1)).setModerationStatus(any(), any(), any(), anyString());
    }

    @Test
    void anOverturnLiftsALimitOrALateHoldOfACommentAndNothingElse() {
        lookupRow(false, null, Boolean.TRUE);
        commentEffect.release("POST_COMMENT", commentId.toString(), "limit");
        verify(comments).setLimited(postId, at, commentId, null);
        lookupRow(true, "IN_REVIEW", null);
        commentEffect.release("POST_COMMENT", commentId.toString(), "hold");
        verify(replies).setModerationStatus(parentId, at, commentId, null);
        lookupRow(false, "REJECTED", null);
        commentEffect.release("POST_COMMENT", commentId.toString(), "hold");
        verify(comments, never()).setModerationStatus(postId, at, commentId, null);
    }

    @Test
    void theCommentSourceReadsTheCurrentTextAndKnowsAReplyFromAComment() {
        lookupRow(false, null, null);
        CommentByPostEntity c = CommentByPostEntity.builder().postId(postId).createdAt(at).commentId(commentId).authorId(author).textContent("nice post").deleted(false).build();
        when(comments.findRow(postId, at, commentId)).thenReturn(Optional.of(c));
        RescanSource.Item item = commentEffect.load("POST_COMMENT", commentId.toString()).orElseThrow();
        assertThat(item.reply()).isFalse();
        assertThat(item.submission().textFields()).hasSize(1);
        lookupRow(true, null, null);
        when(replies.findRow(parentId, at, commentId)).thenReturn(Optional.of(ReplyByCommentEntity.builder().parentId(parentId).createdAt(at).replyId(commentId)
                .authorId(author).postId(postId).textContent("thanks").deleted(false).build()));
        assertThat(commentEffect.load("POST_COMMENT", commentId.toString()).orElseThrow().reply()).isTrue();
        c.setDeleted(true);
        lookupRow(false, null, null);
        assertThat(commentEffect.load("POST_COMMENT", commentId.toString())).as("a deleted comment").isEmpty();
    }

    // ───────────── chat ─────────────

    final MessageByIdRepository messages = mock(MessageByIdRepository.class);
    final MessageService messageService = mock(MessageService.class);
    final ChatTextEffect chatEffect = new ChatTextEffect(messages, provider(messageService));

    private MessageByIdEntity message(String status, boolean deleted) {
        MessageByIdEntity m = MessageByIdEntity.builder().messageId(9L).conversationId(UUID.randomUUID()).senderId(author).type("TEXT").body("hi there")
                .moderationStatus(status).deleted(deleted).build();
        when(messages.findById(9L)).thenReturn(Optional.of(m));
        return m;
    }

    @Test
    void aChatMessageIsLimitedByALateCheckAndOnlyChildSafetyTakesItDown() {
        message(null, false);
        chatEffect.raise("CHAT_MESSAGE", "9", v("limit"));
        chatEffect.raise("CHAT_MESSAGE", "9", v("hold"));
        chatEffect.raise("CHAT_MESSAGE", "9", v("block"));
        verify(messageService, org.mockito.Mockito.times(3)).limitDelivered(9L);
        verify(messageService, never()).tombstoneDelivered(anyLong());
        chatEffect.raise("CHAT_MESSAGE", "9", v("escalate"));
        verify(messageService).tombstoneDelivered(9L);
        chatEffect.raise("CHAT_MESSAGE", "9", v("allow"));
        verify(messageService, org.mockito.Mockito.times(3)).limitDelivered(9L);
    }

    @Test
    void aChatOverturnClearsTheFlagAndTheSourceSkipsHeldOrDeletedMessages() {
        message(null, false);
        chatEffect.release("CHAT_MESSAGE", "9", "limit");
        verify(messageService).unlimit(9L);
        assertThat(chatEffect.load("CHAT_MESSAGE", "9")).isPresent();
        message("IN_REVIEW", false);
        assertThat(chatEffect.load("CHAT_MESSAGE", "9")).as("a held message has its own case").isEmpty();
        message(null, true);
        assertThat(chatEffect.load("CHAT_MESSAGE", "9")).isEmpty();
        assertThat(chatEffect.load("CHAT_MESSAGE", "oops")).isEmpty();
    }

    private static long anyLong() { return org.mockito.ArgumentMatchers.anyLong(); }

    // ───────────── bio ─────────────

    final UserProfileRepository profiles = mock(UserProfileRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final ProfileTextEffect profileEffect = new ProfileTextEffect(profiles, jdbc, provider(guest), provider(null));

    @Test
    void aLateDecisionOnABioSetsTheFlagAndAnOverturnClearsItButANameHasNoSource() {
        String ref = author + ":bio";
        profileEffect.raise("USER", ref, v("limit"));
        verify(jdbc).update(anyString(), eq(true), eq(author), eq(true));
        verify(guest).guestVisibilityChanged(author);
        profileEffect.release("USER", ref, "limit");
        verify(jdbc).update(anyString(), eq(false), eq(author), eq(false));
        profileEffect.raise("USER", author + ":display_name", v("block"));
        profileEffect.raise("USER", ref, v("allow"));
        verify(jdbc, org.mockito.Mockito.times(2)).update(anyString(), anyBoolean(), any(UUID.class), anyBoolean());
        assertThat(profileEffect.load("USER", author + ":display_name")).as("names are only swept at night, never changed").isEmpty();
        UserProfile p = new UserProfile();
        p.setProfileBio("a short bio");
        when(profiles.findByUserId(author)).thenReturn(Optional.of(p));
        RescanSource.Item item = profileEffect.load("USER", ref).orElseThrow();
        assertThat(item.submission().textFields()).extracting(f -> f.name()).containsExactly("profile_bio");
    }

    // ───────────── the overturn dispatcher ─────────────

    private static DecisionStore.Row decision(String action, UUID caseId, String type, String ref) {
        return new DecisionStore.Row(UUID.randomUUID(), Instant.now(), UUID.randomUUID(), "caption", "en", action, List.of(), 5, null, 0, true, true, "none", false, false,
                "m", "c", new byte[16], type, ref, null, caseId, null);
    }

    @Test
    void anOverturnReleasesALimitAndALateHoldButNeverAHoldThatHasACase() {
        RescanEffect effect = mock(RescanEffect.class);
        when(effect.supports("POST")).thenReturn(true);
        ObjectProvider<RescanEffect> effects = mock(ObjectProvider.class);
        when(effects.orderedStream()).thenAnswer(i -> java.util.stream.Stream.of(effect));
        ak.dev.nibras.app.moderation.text.store.DecisionStore relDecisions = mock(ak.dev.nibras.app.moderation.text.store.DecisionStore.class);
        when(relDecisions.latestForEntity(any(), any())).thenReturn(java.util.Optional.empty());
        when(relDecisions.raised(any())).thenReturn(true);
        TextItemRelease release = new TextItemRelease(effects, relDecisions);
        assertThat(release.release(decision("limit", null, "POST", "p1"))).isTrue();
        verify(effect).release("POST", "p1", "limit");
        assertThat(release.release(decision("hold", null, "POST", "p2"))).as("a late hold").isTrue();
        verify(effect).release("POST", "p2", "hold");
        assertThat(release.release(decision("hold", UUID.randomUUID(), "POST", "p3"))).as("the case applier publishes it").isFalse();
        assertThat(release.release(decision("allow", null, "POST", "p4"))).isFalse();
        assertThat(release.release(decision("limit", null, "CHAT_MESSAGE", "9"))).as("no effect for that kind").isFalse();
        assertThat(release.release(decision("limit", null, null, null))).isFalse();
        verify(effect, never()).release("POST", "p3", "hold");
    }
}
