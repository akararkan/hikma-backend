package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.text.rules.TextMod;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The pipeline of BRIEF 5.1 over the fakes: modes, roll-out, fail open, child safety, the chat cap, strictness of names, strikes, no text kept. */
class TextModerationServiceTest {

    private final UUID alice = UUID.randomUUID();

    // ───────────── modes ─────────────

    @Test
    void offDoesNothingAndWritesNothing() {
        TextModRig r = new TextModRig();
        r.lexiconStore.live(WORD_1, "any", "threat", 3, "word");
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false);
        assertThat(res.any()).isFalse();
        assertThat(r.decisions.rows).isEmpty();
        assertThat(r.model.classifyCalls).isZero();
    }

    @Test
    void shadowDecidesAndStoresADecisionThatActsOnNothing() {
        TextModRig r = new TextModRig();
        r.configStore.all("shadow", 0);
        r.model.score = 0.99;
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH), false);
        assertThat(res.worst()).as("nothing acts").isNull();
        assertThat(res.handled()).isEmpty();
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.action()).isEqualTo("block");              // what it WOULD have done is stored, for the two weeks of comparison
        assertThat(row.userId()).as("a shadow decision belongs to nobody").isNull();
        assertThat(row.entityType()).isNull();
        assertThat(r.reviews.items).isEmpty();
        assertThat(r.strikes.byDecision).isEmpty();
        assertThat(r.rescans).isEmpty();
        assertThat(res.fields().get(0).verdict().decisionId()).as("a shadow decision is never shown to anyone").isNull();
    }

    @Test
    void lexiconOnlySkipsTheModelAndTheWordListActs() {
        TextModRig r = new TextModRig();
        r.configStore.all("lexicon_only", 100);
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false);
        assertThat(r.model.classifyCalls).isZero();
        assertThat(r.model.guardCalls).isZero();
        assertThat(res.worst().action()).isEqualTo("hold");
        assertThat(res.worst().acting()).isTrue();
        assertThat(res.handled()).as("lexicon_only does not replace the old scorer").isEmpty();
        assertThat(r.reviews.items).hasSize(1);
    }

    @Test
    void enforceBlocksOnAHighScoreAndKeepsTheTextOnlyInTheReviewCopy() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.99;
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH), false);
        assertThat(res.worst().action()).isEqualTo("block");
        assertThat(res.handled()).containsExactly("body");
        assertThat(res.worst().decisionId()).isNotNull();
        assertThat(res.worst().appealable()).isTrue();
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.entityType()).isEqualTo("POST_COMMENT");
        assertThat(row.scoreBucket()).isEqualTo(9);
        assertThat(row.review()).isTrue();
        assertThat(row.strike()).isEqualTo("after_review");
        assertThat(r.decisions.rows.toString()).as("no text in a decision row").doesNotContain("ordinary english");
        assertThat(row.textHash()).hasSize(16);
        ReviewStore.Item review = r.reviews.items.values().iterator().next();
        assertThat(review.text()).isEqualTo(ENGLISH);
        assertThat(review.priority()).isEqualTo(2);
        assertThat(review.expiresAt()).isBeforeOrEqualTo(review.createdAt().plus(Duration.ofDays(30)));
        assertThat(r.strikes.byDecision.get(row.id()).state()).isEqualTo("pending");
    }

    // ───────────── roll-out ─────────────

    @Test
    void rolloutBucketIsStableAndRoughlyTheRightSize() {
        UUID id = UUID.randomUUID();
        assertThat(TextConfigService.bucket(id)).isEqualTo(TextConfigService.bucket(id));
        int in = 0;
        for (int i = 0; i < 2000; i++) if (TextConfigService.inRollout(UUID.randomUUID(), 10)) in++;
        assertThat(in).isBetween(120, 290);                         // 10% of 2000, with room
        assertThat(TextConfigService.inRollout(id, 0)).isFalse();
        assertThat(TextConfigService.inRollout(id, 100)).isTrue();
        assertThat(TextConfigService.inRollout(null, 50)).as("unknown person is not in a partial roll-out").isFalse();
        // growing the percent never moves somebody out
        for (int i = 0; i < 300; i++) {
            UUID u = UUID.randomUUID();
            if (TextConfigService.inRollout(u, 10)) assertThat(TextConfigService.inRollout(u, 50)).isTrue();
        }
    }

    @Test
    void outsideTheRolloutGetsShadowAndStaffAreAlwaysInside() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 0);
        UUID boss = UUID.randomUUID();
        r.staff.add(boss);
        assertThat(r.config.effectiveMode("comment", alice, false)).isEqualTo("shadow");
        assertThat(r.config.effectiveMode("comment", boss, r.staff.contains(boss))).isEqualTo("enforce");
        r.props.setEnabled(false);
        assertThat(r.config.effectiveMode("comment", boss, true)).as("the master switch").isEqualTo("off");
    }

    // ───────────── fail open ─────────────

    @Test
    void aModelThatFailsNeverBlocksHoldsOrStrikesAnybody() {
        for (int how = 0; how < 3; how++) {
            TextModRig r = new TextModRig();
            r.configStore.all("enforce", 100);
            if (how == 0) r.model.throwOnClassify = true;
            if (how == 1) r.model.ready = false;
            if (how == 2) r.model.nullAnswer = true;
            TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH), false);
            assertThat(res.worst().action()).as("case " + how).isEqualTo("allow");
            assertThat(res.worst().rescan()).isTrue();
            assertThat(r.reviews.items).isEmpty();
            assertThat(r.strikes.byDecision).isEmpty();
            assertThat(r.rescans).as("the lost score is asked for again later").hasSize(1);
        }
    }

    @Test
    void aTimeoutOnOnePieceKeepsTheScoreOfTheOthersAndAsksForARescan() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.pieces = java.util.Arrays.asList(0.99, null);
        String longText = (ENGLISH + " ").repeat(30);                 // two pieces
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, longText), false);
        assertThat(res.worst().action()).isEqualTo("block");
        assertThat(res.worst().rescan()).isTrue();
    }

    @Test
    void theGuardIsAskedOnceAndNeverRetried() {
        String kurdish = "ئەمە نووسینێکی ئاساییە کە خەڵک ھەموو رۆژێک دەینووسن لە لاپەڕەکان";
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.65;                                          // above guardFrom (0.5) in a language with no measured coverage: the guard is wanted
        r.model.guard = null;                                          // and it answers nothing
        TextModerationService.Verdict none = r.service.evaluate(r.comment(alice, kurdish), false).worst();
        assertThat(r.model.guardCalls).as("one question, no retry").isEqualTo(1);
        assertThat(none.rescan()).as("no answer = decide without it and look again later").isTrue();
        assertThat(none.action()).isEqualTo("allow");

        TextModRig g = new TextModRig();
        g.configStore.all("enforce", 100);
        g.model.score = 0.65;
        g.model.guard = new TextMod.Guard("unsafe", List.of("violence"));
        TextModerationService.Verdict held = g.service.evaluate(g.comment(alice, kurdish), false).worst();
        assertThat(g.model.guardCalls).isEqualTo(1);
        assertThat(held.action()).as("an unsafe answer is a floor of hold").isEqualTo("hold");
    }

    @Test
    void aFailedSaveDoesNotChangeTheAction() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.99;
        r.decisions.failInsert = true;
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH), false);
        assertThat(res.worst().action()).isEqualTo("block");
        assertThat(res.worst().decisionId()).isNull();
        assertThat(res.worst().appealable()).isFalse();
        assertThat(r.registry.counter("modtext.persist.failed").count()).isEqualTo(1.0);
    }

    // ───────────── child safety ─────────────

    @Test
    void childSafetyEscalatesWithTheModelDownAndInLexiconOnly() {
        for (String mode : List.of("enforce", "lexicon_only")) {
            TextModRig r = new TextModRig();
            r.configStore.all(mode, 100);
            r.model.ready = false;
            r.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
            TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false);
            TextModerationService.Verdict v = res.worst();
            assertThat(v.action()).as(mode).isEqualTo("escalate");
            assertThat(v.wireAction()).as("the app never learns it is a child-safety case").isEqualTo("block");
            assertThat(v.appealable()).isFalse();
            ReviewStore.Item review = r.reviews.items.values().iterator().next();
            assertThat(review.priority()).isEqualTo(1);
            assertThat(r.strikes.byDecision.get(v.decisionId()).state()).as("strike now").isEqualTo("active");
        }
    }

    @Test
    void chatIsNeverRejectedByScoreButChildSafetyStillWorks() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.999;
        TextModerationService.SubmissionResult res = r.service.evaluate(r.chat(alice, ENGLISH), false);
        assertThat(res.worst().action()).as("capped at limit").isEqualTo("limit");
        assertThat(r.model.guardCalls).as("chat is the light check").isZero();
        assertThat(r.reviews.items).as("chat text is never copied").isEmpty();
        assertThat(r.decisions.rows.values()).allMatch(d -> d.surface().equals("chat"));

        r.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        r.settle();
        TextModerationService.SubmissionResult bad = r.service.evaluate(r.chat(alice, ENGLISH + " " + WORD_1), false);
        assertThat(bad.worst().action()).isEqualTo("escalate");
        assertThat(r.reviews.items).as("even then no chat text is copied").isEmpty();
        assertThat(r.strikes.byDecision.values()).anyMatch(s -> s.state().equals("active"));
    }

    @Test
    void aChatNudgeCarriesTheSenderHint() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.80;
        TextModerationService.Verdict v = r.service.evaluate(r.chat(alice, ENGLISH), false).worst();
        assertThat(v.action()).isEqualTo("nudge");
        assertThat(v.hint()).isEqualTo("mod.nudgeSent");
    }

    // ───────────── identity, strikes, care card ─────────────

    @Test
    void namesAreStrictAnyListedWordBlocksAndNoStrikeIsGiven() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "profanity", 1, "word");
        ModerationSubmission sub = ModerationSubmission.of(ModeratedEntityType.CONVERSATION, UUID.randomUUID().toString(), alice).field("title", "my " + WORD_1 + " group");
        TextModerationService.Verdict v = r.service.evaluate(sub, false).worst();
        assertThat(v.action()).isEqualTo("block");
        assertThat(v.messageKey()).isEqualTo("mod.blockName");
        assertThat(r.decisions.only().strike()).isEqualTo("none");
        assertThat(r.strikes.byDecision).isEmpty();
    }

    @Test
    void threeActiveStrikesRaiseTheLevelByOne() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.65;                                           // the nudge band of a public text in a strong language
        assertThat(r.service.evaluate(r.comment(alice, ENGLISH), false).worst().action()).isEqualTo("nudge");
        r.activeStrikes.set(3);
        assertThat(r.service.evaluate(r.comment(alice, ENGLISH), false).worst().action()).isEqualTo("limit");
        r.activeStrikes.set(2);
        assertThat(r.service.evaluate(r.comment(alice, ENGLISH), false).worst().action()).isEqualTo("nudge");
    }

    @Test
    void oneSubmissionEarnsAtMostOneStrikeAndOneReviewCopy() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.99;
        ModerationSubmission sub = ModerationSubmission.of(ModeratedEntityType.POST, UUID.randomUUID().toString(), alice)
                .field("body", ENGLISH).field("location", ENGLISH + " again");
        TextModerationService.SubmissionResult res = r.service.evaluate(sub, false);
        assertThat(res.fields()).hasSize(2);
        assertThat(r.decisions.rows).hasSize(2);
        assertThat(r.strikes.byDecision).hasSize(1);
        assertThat(r.reviews.items).hasSize(1);
        r.service.attachCase(res.decisionIds(), UUID.randomUUID());
        assertThat(r.decisions.rows.values()).allMatch(d -> d.caseId() != null);
    }

    @Test
    void theCareCardIsOnlyShownWhenTheOwnerSwitchedItOn() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "self_harm", 2, "word");
        TextModerationService.Verdict off = r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false).worst();
        assertThat(off.supportCard()).isFalse();
        assertThat(r.decisions.rows.values().iterator().next().supportCard()).as("the decision still records it").isTrue();
        r.props.setSupportCardEnabled(true);
        TextModerationService.Verdict on = r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false).worst();
        assertThat(on.supportCard()).isTrue();
        assertThat(on.action()).as("self-harm is never a level").isEqualTo("allow");
    }

    // ───────────── the advisory check ─────────────

    @Test
    void checkInANonEnforceModeAnswersAllowWithNoDecisionAndDoesNoWork() {
        for (String mode : List.of("off", "shadow", "lexicon_only")) {
            TextModRig r = new TextModRig();
            r.configStore.all(mode, 100);
            r.model.score = 0.99;
            TextModerationService.Verdict v = r.service.check(alice, "comment", ENGLISH, null);
            assertThat(v.action()).as(mode).isEqualTo("allow");
            assertThat(v.decisionId()).isNull();
            assertThat(r.model.classifyCalls).isZero();
            assertThat(r.decisions.rows).isEmpty();
        }
    }

    @Test
    void checkInEnforceStoresAnAdvisoryDecisionWithNoReviewNoStrikeNoRescan() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.model.score = 0.99;
        TextModerationService.Verdict v = r.service.check(alice, "comment", ENGLISH, null);
        assertThat(v.action()).isEqualTo("block");
        assertThat(v.decisionId()).isNotNull();
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.entityType()).as("advisory").isNull();
        assertThat(r.reviews.items).isEmpty();
        assertThat(r.strikes.byDecision).isEmpty();
        assertThat(r.rescans).isEmpty();
    }

    @Test
    void checkReturnsAnEscalationAsABlockAndNeverAppealable() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        TextModerationService.Verdict v = r.service.check(alice, "bio", ENGLISH + " " + WORD_1, null);
        assertThat(v.action()).isEqualTo("escalate");
        assertThat(v.wireAction()).isEqualTo("block");
        assertThat(v.appealable()).isFalse();
    }

    @Test
    void checkRefusesBadInputAndTheSurfacesItDoesNotTake() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        assertThatThrownBy(() -> r.service.check(alice, "comment", "   ", null)).isInstanceOfSatisfying(TextModerationService.InvalidText.class, e -> assertThat(e.reason()).isEqualTo("empty"));
        assertThatThrownBy(() -> r.service.check(alice, "comment", "x".repeat(6001), null)).isInstanceOfSatisfying(TextModerationService.InvalidText.class, e -> assertThat(e.reason()).isEqualTo("too_long"));
        assertThatThrownBy(() -> r.service.check(alice, "comment", null, null)).isInstanceOf(TextModerationService.InvalidText.class);
    }

    @Test
    void checkWithAParentIsAReplyAndChatAndSearchAreNotAccepted() {
        TextModRig r = new TextModRig();
        r.configStore.set("reply", "enforce", 100);
        r.model.score = 0.01;
        r.service.check(alice, "comment", ENGLISH, "c_81");
        assertThat(r.decisions.only().surface()).isEqualTo("reply");
        assertThatThrownBy(() -> r.service.check(alice, "chat", ENGLISH, null)).isInstanceOfSatisfying(TextModerationService.InvalidText.class, e -> assertThat(e.reason()).isEqualTo("surface"));
        assertThatThrownBy(() -> r.service.check(alice, "search", ENGLISH, null)).isInstanceOf(TextModerationService.InvalidText.class);
    }

    @Test
    void theAnswerOfACheckBudgetIsTheConfiguredOne() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.props.setPreflightBudgetMs(700);
        r.service.check(alice, "comment", ENGLISH, null);
        assertThat(r.model.lastBudget).isEqualTo(Duration.ofMillis(700));
        r.service.evaluate(r.chat(alice, ENGLISH), false);
        assertThat(r.model.lastBudget).as("chat has its own, shorter budget").isEqualTo(Duration.ofMillis(400));
    }

    // ───────────── the nightly name recheck ─────────────

    @Test
    void aNameThatIsOnTheListTodayMakesOneReviewAndIsNeverRenamed() {
        TextModRig r = new TextModRig();
        r.configStore.set("username", "enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "profanity", 1, "word");
        assertThat(r.service.recheckName(alice, "username", "x" + WORD_1)).isFalse();         // not the same token: no hit
        assertThat(r.service.recheckName(alice, "username", WORD_1)).isTrue();
        assertThat(r.reviews.items).hasSize(1);
        assertThat(r.service.recheckName(alice, "username", WORD_1)).as("the same name is not queued twice").isFalse();
        assertThat(r.reviews.items).hasSize(1);
        assertThat(r.strikes.byDecision).as("names never give a strike").isEmpty();
        r.configStore.set("username", "off", 0);
        r.settle();
        assertThat(r.service.recheckName(UUID.randomUUID(), "username", WORD_1)).as("a surface that is off is not rechecked").isFalse();
    }

    // ───────────── ids, hashing ─────────────

    @Test
    void theHashIsKeyedPerSurfaceAndSixteenBytes() {
        TextHasher a = TextHasher.withKey("key-one-key-one-key-one-key-one-1"), b = TextHasher.withKey("key-two-key-two-key-two-key-two-2");
        assertThat(a.hash("comment", "same text")).hasSize(16).isEqualTo(a.hash("comment", "same text"));
        assertThat(a.hash("comment", "same text")).isNotEqualTo(b.hash("comment", "same text"));
        assertThat(a.hash("comment", "same text")).isNotEqualTo(a.hash("bio", "same text"));
        assertThat(TextHasher.withKey("").ephemeral()).isTrue();
    }

    @Test
    void scoreBucketsAreZeroToTen() {
        assertThat(TextModerationService.bucket(null)).isNull();
        assertThat(TextModerationService.bucket(0.0)).isZero();
        assertThat(TextModerationService.bucket(0.55)).isEqualTo(5);
        assertThat(TextModerationService.bucket(1.0)).isEqualTo(10);
        assertThat(TextModerationService.bucket(7.0)).isEqualTo(10);
        assertThat(TextMod.ACTIONS).contains("escalate");
    }
}
