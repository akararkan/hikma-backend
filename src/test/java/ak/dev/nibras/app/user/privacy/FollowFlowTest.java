package ak.dev.nibras.app.user.privacy;

import ak.dev.nibras.app.rabbitmq.publisher.UserEventPublisher;
import ak.dev.nibras.app.user.dto.response.SocialActionResponse;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.entity.UserFollowId;
import ak.dev.nibras.app.user.repository.*;
import ak.dev.nibras.app.user.service.impl.UserSocialServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** POST/DELETE /users/{id}/follow against public and private accounts (docs/privacy/PRIVATE_ACCOUNTS.md §4). */
class FollowFlowTest {

    final UUID me = UUID.randomUUID(), target = UUID.randomUUID();
    UserRepository users;
    UserFollowRepository follows;
    UserBlockRepository blocks;
    UserEventPublisher events;
    ak.dev.nibras.app.post.cassandra.service.FeedTimelineService timeline;
    AccountPrivacyService privacy;
    UserSocialServiceImpl social;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        follows = mock(UserFollowRepository.class);
        blocks = mock(UserBlockRepository.class);
        events = mock(UserEventPublisher.class);
        timeline = mock(ak.dev.nibras.app.post.cassandra.service.FeedTimelineService.class);
        privacy = mock(AccountPrivacyService.class);
        when(privacy.followState(any(), any())).thenReturn(FollowState.NONE);
        when(privacy.canSee(any(), any())).thenReturn(true);
        for (UUID id : List.of(me, target)) {
            User u = User.builder().id(id).username("u" + id.toString().substring(0, 4)).fname("F").lname("L")
                    .email(id + "@test.local").build();
            when(users.findActiveById(id)).thenReturn(Optional.of(u));
            when(users.findById(id)).thenReturn(Optional.of(u));
        }
        social = new UserSocialServiceImpl(users, follows, blocks,
                mock(ak.dev.nibras.app.chat.attachments.ChatMediaLifecycle.class), mock(UserRestrictionRepository.class),
                mock(ak.dev.nibras.app.user.mapper.UserMapper.class), events, timeline,
                mock(ak.dev.nibras.app.activity.service.UserActivityService.class),
                mock(ak.dev.nibras.app.user.search.service.UserSearchService.class),
                mock(ak.dev.nibras.app.post.cassandra.service.FriendSuggestionService.class), privacy);
        User principal = User.builder().id(me).username("me").fname("M").lname("E").email("me@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void followingAPrivateAccountCreatesARequestNotAFollow() {
        when(privacy.isPrivate(target)).thenReturn(true);
        when(privacy.request(me, target)).thenReturn(new AccountPrivacyService.RequestOutcome(true));
        when(privacy.followState(me, target)).thenReturn(FollowState.REQUESTED);
        SocialActionResponse r = social.follow(target);
        assertThat(r.action()).isEqualTo("REQUESTED");
        assertThat(r.updatedStatus().isRequested()).isTrue();
        assertThat(r.updatedStatus().followState()).isEqualTo("REQUESTED");
        assertThat(r.updatedStatus().isFollowing()).isFalse();
        verify(follows, never()).insert(any());
        verify(events, never()).publishFollowed(any(), any());   // no NEW_FOLLOWER notification
        verify(timeline, never()).backfillFollowerFeed(any(), any());
    }

    @Test
    void followingAPublicAccountIsUnchangedAndClearsAStaleRequest() {
        when(privacy.isPrivate(target)).thenReturn(false);
        SocialActionResponse r = social.follow(target);
        assertThat(r.action()).isEqualTo("FOLLOWED");
        verify(follows).insert(any());
        verify(events).publishFollowed(any(), any());
        verify(privacy).cancel(me, target);
        verify(privacy, never()).request(any(), any());
    }

    @Test
    void alreadyFollowingAPrivateAccountStaysFollowed() {
        when(privacy.isPrivate(target)).thenReturn(true);
        when(follows.existsById(new UserFollowId(me, target))).thenReturn(true);
        assertThat(social.follow(target).action()).isEqualTo("FOLLOWED");
        verify(privacy, never()).request(any(), any());
    }

    @Test
    void unfollowButtonCancelsAPendingRequest() {
        when(follows.existsById(new UserFollowId(me, target))).thenReturn(false);
        when(privacy.cancel(me, target)).thenReturn(true);
        assertThat(social.unfollow(target).action()).isEqualTo("REQUEST_CANCELLED");
        verify(follows, never()).deleteById(any());
    }

    @Test
    void blockingClearsPendingRequests() {
        when(blocks.isBlocking(me, target)).thenReturn(false);
        social.block(target);
        verify(privacy).onBlocked(me, target);
    }

    @Test
    void statusCarriesThePrivateAccountFields() {
        when(privacy.isPrivate(target)).thenReturn(true);
        when(privacy.canSee(me, target)).thenReturn(false);
        when(privacy.followState(me, target)).thenReturn(FollowState.FOLLOWS_YOU);
        var s = social.getSocialStatus(target);
        assertThat(s.accountPrivate()).isTrue();
        assertThat(s.canViewContent()).isFalse();
        assertThat(s.followState()).isEqualTo("FOLLOWS_YOU");
        assertThat(s.isRequested()).isFalse();
    }
}
