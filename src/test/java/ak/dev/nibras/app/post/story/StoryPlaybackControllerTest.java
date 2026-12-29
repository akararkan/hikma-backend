package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoryPlaybackControllerTest {

    final StoryPlaybackService playback = mock(StoryPlaybackService.class);
    final StorySeenService seen = mock(StorySeenService.class);
    final StoryEngagementService engagement = mock(StoryEngagementService.class);
    final StorySocialService social = mock(StorySocialService.class);
    final StoryPlaybackController c = new StoryPlaybackController(playback, seen, engagement, social);
    final User me = mock(User.class);
    final UUID myId = UUID.randomUUID(), other = UUID.randomUUID(), story = UUID.randomUUID();

    StoryPlaybackControllerTest() { when(me.getId()).thenReturn(myId); }

    @Test
    void everyWriteAndTheTrayNeedASignedInUser() {
        assertThatThrownBy(() -> c.tray(null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.markSeen(new StoryDtos.SeenRequest(List.of(story)), null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.markAuthorSeen(other, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.react(story, new StoryDtos.ReactionRequest("HEART"), null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.unreact(story, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.reply(story, new StoryDtos.ReplyRequest("hi", null), null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.viewers(story, 30, null, null, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.insights(story, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.patch(story, new StoryDtos.PatchRequest("PUBLIC", null, null), null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.muted(null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.mute(other, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> c.hideFrom(other, null)).isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void openingAPersonIsAnAccountAction_noTokenIs401AndNothingIsRead() {
        assertThatThrownBy(() -> c.person(other, null)).isInstanceOf(UnauthorizedException.class);
        verify(playback, org.mockito.Mockito.never()).playback(any(), any());
        c.person(other, me);
        verify(playback).playback(other, myId);
    }

    @Test
    void theTrayAndSeenCallsUseTheCallerFromTheToken() {
        StoryDtos.Tray tray = new StoryDtos.Tray(Instant.now(), List.of());
        when(playback.tray(myId)).thenReturn(tray);
        assertThat(c.tray(me)).isSameAs(tray);
        c.markSeen(new StoryDtos.SeenRequest(List.of(story)), me);
        verify(seen).markSeen(myId, List.of(story));
        c.markSeen(null, me);                                                      // a missing body reaches the service as null → 400 there
        verify(seen).markSeen(myId, null);
        c.markAuthorSeen(other, me);
        verify(seen).markAuthorSeen(myId, other);
    }

    @Test
    void aReplyAnswersCreated() {
        when(engagement.reply(myId, story, "hi", "n1")).thenReturn(new StoryDtos.ReplyResult(UUID.randomUUID(), 9L));
        ResponseEntity<StoryDtos.ReplyResult> r = c.reply(story, new StoryDtos.ReplyRequest("hi", "n1"), me);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(r.getBody().messageId()).isEqualTo(9L);
    }

    @Test
    void reactionsMuteAndHideRouteToTheServices() {
        c.react(story, new StoryDtos.ReactionRequest("FIRE"), me);
        verify(engagement).react(myId, story, "FIRE");
        assertThat(c.unreact(story, me).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(engagement).unreact(myId, story);
        assertThat(c.mute(other, me).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(social).mute(myId, other);
        c.unmute(other, me);
        verify(social).unmute(myId, other);
        c.hideFrom(other, me);
        verify(social).hideFrom(myId, other);
        c.unhideFrom(other, me);
        verify(social).unhideFrom(myId, other);
    }

    @Test
    void listsAreWrappedInAnItemsObject() {
        when(social.mutedList(myId)).thenReturn(List.of());
        when(social.hiddenList(myId)).thenReturn(List.of());
        assertThat(c.muted(me)).containsOnlyKeys("items");
        assertThat(c.hiddenFrom(me)).containsOnlyKeys("items");
    }

    @Test
    void ownerToolsPassTheirArguments() {
        c.viewers(story, 20, 123L, "sa", me);
        verify(engagement).viewers(myId, story, 20, 123L, "sa");
        c.insights(story, me);
        verify(engagement).insights(myId, story);
        StoryDtos.PatchRequest patch = new StoryDtos.PatchRequest("ONLY_ME", "OFF", true);
        c.patch(story, patch, me);
        verify(engagement).patch(eq(myId), eq(story), any());
    }
}
