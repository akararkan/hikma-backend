package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.common.notification.NotificationKind;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraNotificationService.DeliverRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Fact gathering around the pure decision: unapproved content, muted people, caps, cool-down and the feature flag. */
@SuppressWarnings("unchecked")
class NotificationPolicyServiceTest {

    NotificationSettingsV2Service settings = mock(NotificationSettingsV2Service.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> ops = mock(ValueOperations.class);
    NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    PostByIdRepository posts = mock(PostByIdRepository.class);
    NotificationFeatureGuard guard = new NotificationFeatureGuard();
    NotificationPolicyService policy;

    UUID me = UUID.randomUUID(), actor = UUID.randomUUID(), post = UUID.randomUUID(), author = UUID.randomUUID();

    @BeforeEach void setUp() {
        ReflectionTestUtils.setField(guard, "notifications", true);
        policy = new NotificationPolicyService(settings, redis, jdbc, posts, guard);
        ReflectionTestUtils.setField(policy, "cooldownMinutes", 10);
        ReflectionTestUtils.setField(policy, "perHour", 10);
        ReflectionTestUtils.setField(policy, "dailyCap", 20);
        ReflectionTestUtils.setField(policy, "dedupeSeconds", 30);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);   // first time we see this event
        when(settings.resolve(any(), any(), any())).thenReturn(new NotificationSettingsV2Service.Resolved(true, true, "WHEN_UNLOCKED", "MESSAGES", false, false));
    }

    private DeliverRequest req(NotificationKind kind, String resourceType, UUID resourceId, UUID recipient) {
        return new DeliverRequest(recipient, kind, "t", "b", actor, resourceType, resourceId, kind.name() + ":" + resourceId);
    }

    @Test void aNormalEventCreatesTheRowAndPushesNow() {
        var v = policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false);
        assertThat(v.outcome().createInbox()).isTrue();
        assertThat(v.outcome().push()).isEqualTo(NotificationDecision.PushMode.NOW);
        assertThat(v.type()).isEqualTo(NotificationCatalogue.SOCIAL_COMMENT);
    }

    @Test void theFeatureFlagTurnsThePolicyOffSoTheLegacyPathRuns() {
        ReflectionTestUtils.setField(guard, "notifications", false);
        assertThat(policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false)).isNull();
    }

    @Test void pendingOrRejectedPostsNeverNotifyAnyoneButTheirOwner() {
        when(posts.findById(post)).thenReturn(Optional.of(PostByIdEntity.builder().id(post).authorId(author).status("PENDING_REVIEW").visibility("PUBLIC").build()));
        var other = policy.evaluate(req(NotificationKind.POST_MENTIONED, "Post", post, me), false);
        assertThat(other.outcome().createInbox()).isFalse();
        assertThat(other.outcome().reason()).isEqualTo(NotificationDecision.Reason.NOT_VISIBLE);
        var owner = policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, author), false);
        assertThat(owner.outcome().createInbox()).isTrue();
    }

    @Test void privateToOthersContentDoesNotNotifyStrangers() {
        when(posts.findById(post)).thenReturn(Optional.of(PostByIdEntity.builder().id(post).authorId(author).status("PUBLISHED").visibility("ONLY_ME").build()));
        assertThat(policy.evaluate(req(NotificationKind.USER_MENTIONED, "Post", post, me), false).outcome().createInbox()).isFalse();
    }

    @Test void deletedContentStillNotifiesSoTheClientCanShowTheCalmUnavailableScreen() {
        when(posts.findById(post)).thenReturn(Optional.empty());
        assertThat(policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false).outcome().createInbox()).isTrue();
    }

    @Test void aLookupFailureDoesNotSilentlyDropNotifications() {
        when(posts.findById(post)).thenThrow(new IllegalStateException("cassandra down"));
        assertThat(policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false).outcome().createInbox()).isTrue();
    }

    @Test void aMutedPersonCreatesNothing() {
        when(settings.isActorMuted(me, actor)).thenReturn(true);
        var v = policy.evaluate(req(NotificationKind.NEW_FOLLOWER, "User", actor, me), false);
        assertThat(v.outcome().createInbox()).isFalse();
        assertThat(v.outcome().reason()).isEqualTo(NotificationDecision.Reason.ACTOR_MUTED);
    }

    @Test void aMutedConversationCreatesNothing() {
        UUID conv = UUID.randomUUID();
        when(jdbc.queryForObject(anyString(), any(Map.class), eq(Integer.class))).thenReturn(1);
        var v = policy.evaluate(req(NotificationKind.NEW_MESSAGE, "Conversation", conv, me), false);
        assertThat(v.outcome().reason()).isEqualTo(NotificationDecision.Reason.CONVERSATION_MUTED);
    }

    @Test void aRetriedEventIsADuplicate() {
        when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);   // the key already existed
        var v = policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false);
        assertThat(v.outcome().reason()).isEqualTo(NotificationDecision.Reason.DUPLICATE);
        assertThat(v.outcome().createInbox()).isFalse();
    }

    @Test void theDailyAndHourlyCountersComeFromRedis() {
        when(ops.get(startsWith("notif:push:h:"))).thenReturn("10");
        var v = policy.evaluate(req(NotificationKind.POST_COMMENTED, "Post", post, me), false);
        assertThat(v.outcome().push()).isEqualTo(NotificationDecision.PushMode.FOLDED);
        assertThat(v.outcome().createInbox()).isTrue();
    }

    @Test void theCooldownOnlyAppliesInsideAnOpenAggregationWindow() {
        when(redis.hasKey(startsWith("notif:cool:"))).thenReturn(true);
        DeliverRequest like = req(NotificationKind.POST_REACTED, "Post", post, me);
        assertThat(policy.evaluate(like, false).outcome().push()).isEqualTo(NotificationDecision.PushMode.NOW);   // first like: window not open yet
        var folded = policy.evaluate(like, true);
        assertThat(folded.outcome().aggregateIntoOpen()).isTrue();
        assertThat(folded.outcome().push()).isEqualTo(NotificationDecision.PushMode.NONE);
        assertThat(folded.outcome().reason()).isEqualTo(NotificationDecision.Reason.COOLDOWN);
    }

    @Test void unreadableSettingsFallBackToCategoryDefaults() {
        when(settings.resolve(any(), any(), any())).thenThrow(new IllegalStateException("db"));
        var like = policy.evaluate(req(NotificationKind.POST_REACTED, "Post", post, me), false);
        assertThat(like.outcome().createInbox()).isTrue();
        assertThat(like.outcome().push()).as("likes are inbox-only by default").isEqualTo(NotificationDecision.PushMode.NONE);
    }

    @Test void pushSentFeedsTheCountersAndTheCooldown() {
        policy.pushSent(me, NotificationCatalogue.SOCIAL_LIKE, "POST_REACTED:" + post);
        verify(ops).increment(startsWith("notif:push:h:"));
        verify(ops).increment(startsWith("notif:push:d:"));
        verify(ops).set(startsWith("notif:cool:"), eq("1"), eq(Duration.ofMinutes(10)));
        policy.pushSent(me, NotificationCatalogue.CHAT_MESSAGE, "NEW_MESSAGE:x");     // P0: exempt from caps
        verify(ops, times(1)).increment(startsWith("notif:push:h:"));
    }
}
