package ak.dev.nibras.app.notify;

import ak.dev.nibras.app.notify.NotificationDecision.Facts;
import ak.dev.nibras.app.notify.NotificationDecision.Outcome;
import ak.dev.nibras.app.notify.NotificationDecision.PushMode;
import ak.dev.nibras.app.notify.NotificationDecision.Reason;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static ak.dev.nibras.app.notify.NotificationCatalogue.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Every rule of brief §3.3, in order, plus aggregation, caps, quiet hours and locked categories. */
class NotificationDecisionTest {

    private static final NotificationDecision.Limits L = NotificationDecision.Limits.DEFAULT;

    private static Outcome decide(Facts f) { return NotificationDecision.decide(f, L); }

    @Test void happyPathCreatesInboxAndPushesNow() {
        Outcome o = decide(Facts.ok(SOCIAL_COMMENT));
        assertThat(o.createInbox()).isTrue();
        assertThat(o.push()).isEqualTo(PushMode.NOW);
        assertThat(o.reason()).isEqualTo(Reason.OK);
    }

    @Test void rule1_neverNotifyYourself() {
        Outcome o = decide(Facts.ok(SOCIAL_COMMENT).withSelf(true));
        assertThat(o).isEqualTo(new Outcome(false, false, PushMode.NONE, Reason.SELF));
    }

    @Test void rule2_blockedEitherWayCreatesNothing() {
        Outcome o = decide(Facts.ok(SOCIAL_FOLLOW).withBlocked(true));
        assertThat(o.createInbox()).isFalse();
        assertThat(o.reason()).isEqualTo(Reason.BLOCKED);
    }

    @Test void rule3_mutedActorAndMutedConversationCreateNothing() {
        assertThat(decide(Facts.ok(SOCIAL_LIKE).withActorMuted(true)).reason()).isEqualTo(Reason.ACTOR_MUTED);
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withConversationMuted(true)).reason()).isEqualTo(Reason.CONVERSATION_MUTED);
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withConversationMuted(true)).createInbox()).isFalse();
    }

    @Test void rule4_inboxAndPushSwitchesAreSeparate() {
        Outcome pushOff = decide(Facts.ok(SOCIAL_LIKE).withPush(false));
        assertThat(pushOff.createInbox()).isTrue();                    // likes: inbox only
        assertThat(pushOff.push()).isEqualTo(PushMode.NONE);
        assertThat(pushOff.reason()).isEqualTo(Reason.PUSH_OFF);

        Outcome inboxOff = decide(Facts.ok(SOCIAL_LIKE).withInbox(false));
        assertThat(inboxOff.createInbox()).isFalse();
        assertThat(inboxOff.push()).isEqualTo(PushMode.NONE);
    }

    @Test void rule4_securityIsLockedOn() {
        Outcome o = decide(Facts.ok(SECURITY_LOGIN).withInbox(false).withPush(false).withPaused(true).withQuiet(true));
        assertThat(o.createInbox()).isTrue();
        assertThat(o.push()).isEqualTo(PushMode.NOW);
    }

    @Test void rule5_unapprovedOrInvisibleContentNeverNotifies() {
        Outcome o = decide(Facts.ok(SOCIAL_MENTION).withVisible(false));
        assertThat(o.createInbox()).isFalse();
        assertThat(o.push()).isEqualTo(PushMode.NONE);
        assertThat(o.reason()).isEqualTo(Reason.NOT_VISIBLE);
    }

    @Test void rule6_presenceSuppressesPushButKeepsTheRow() {
        Outcome o = decide(Facts.ok(CHAT_MESSAGE).withViewing(true));
        assertThat(o.createInbox()).isTrue();
        assertThat(o.push()).isEqualTo(PushMode.NONE);
        assertThat(o.reason()).isEqualTo(Reason.PRESENT_IN_THREAD);
    }

    @Test void rule7_quietHoursHoldP1toP3ButStillDeliverP0Silently() {
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withQuiet(true)).push()).isEqualTo(PushMode.NONE);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withQuiet(true)).reason()).isEqualTo(Reason.QUIET_HOURS);
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withQuiet(true)).push()).isEqualTo(PushMode.NOW_SILENT);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withQuiet(true)).createInbox()).isTrue();
    }

    @Test void rule7_pauseStopsAllPushExceptSecurity() {
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withPaused(true)).push()).isEqualTo(PushMode.NONE);
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withPaused(true)).reason()).isEqualTo(Reason.PAUSED);
        assertThat(decide(Facts.ok(SECURITY_LOGIN).withPaused(true)).push()).isEqualTo(PushMode.NOW);
    }

    @Test void rule8_hourlyAndDailyCapsFoldIntoASummaryAndP0IsExempt() {
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withCounts(10, 0)).push()).isEqualTo(PushMode.FOLDED);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withCounts(10, 0)).reason()).isEqualTo(Reason.RATE_LIMITED);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withCounts(3, 20)).reason()).isEqualTo(Reason.DAILY_CAP);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withCounts(9, 19)).push()).isEqualTo(PushMode.NOW);
        assertThat(decide(Facts.ok(CHAT_MESSAGE).withCounts(500, 500)).push()).isEqualTo(PushMode.NOW);
        assertThat(decide(Facts.ok(SOCIAL_COMMENT).withCounts(10, 0)).createInbox()).isTrue();
    }

    @Test void rule9_aggregationFoldsIntoTheOpenWindowAndCooldownSilencesThePush() {
        Outcome first = decide(Facts.ok(SOCIAL_LIKE).withAggregation(true, false));
        assertThat(first.aggregateIntoOpen()).isTrue();
        assertThat(first.push()).isEqualTo(PushMode.NOW);

        Outcome cooling = decide(Facts.ok(SOCIAL_LIKE).withAggregation(true, true));
        assertThat(cooling.aggregateIntoOpen()).isTrue();
        assertThat(cooling.push()).isEqualTo(PushMode.NONE);
        assertThat(cooling.reason()).isEqualTo(Reason.COOLDOWN);
    }

    @Test void rule9_nonAggregableTypesNeverFold() {
        assertThat(decide(Facts.ok(CONTENT_REVIEW).withAggregation(true, false)).aggregateIntoOpen()).isFalse();
        assertThat(decide(Facts.ok(SECURITY_LOGIN).withAggregation(true, true)).push()).isEqualTo(PushMode.NOW);
    }

    @Test void rule10_aRetriedEventNeverProducesASecondNotification() {
        Outcome o = decide(Facts.ok(SOCIAL_COMMENT).withDuplicate(true));
        assertThat(o).isEqualTo(new Outcome(false, false, PushMode.NONE, Reason.DUPLICATE));
    }

    @Test void orderIsRespected_selfBeatsEverything_blockBeatsSettings() {
        Facts all = Facts.ok(SOCIAL_COMMENT).withSelf(true).withBlocked(true).withInbox(false).withVisible(false).withDuplicate(true);
        assertThat(decide(all).reason()).isEqualTo(Reason.SELF);
        assertThat(decide(all.withSelf(false)).reason()).isEqualTo(Reason.BLOCKED);
        assertThat(decide(all.withSelf(false).withBlocked(false)).reason()).isEqualTo(Reason.INBOX_OFF);
        assertThat(decide(all.withSelf(false).withBlocked(false).withInbox(true)).reason()).isEqualTo(Reason.NOT_VISIBLE);
        assertThat(decide(all.withSelf(false).withBlocked(false).withInbox(true).withVisible(true)).reason()).isEqualTo(Reason.DUPLICATE);
    }

    /** Every catalogue type behaves: P0 types are never folded or held by a cap. */
    @ParameterizedTest @EnumSource(NotificationCatalogue.class)
    void p0TypesAreExemptFromCaps(NotificationCatalogue t) {
        Outcome o = decide(Facts.ok(t).withCounts(1000, 1000));
        if (t.priority() == NotificationCatalogue.Priority.P0) assertThat(o.push()).isEqualTo(PushMode.NOW);
        else assertThat(o.push()).isEqualTo(PushMode.FOLDED);
    }
}
