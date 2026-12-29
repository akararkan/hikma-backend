package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The reviewer queue, the appeal rules (one per decision, another reviewer, an overturn cancels the strike) and the author's own list. */
class TextReviewAndAppealTest {

    private final UUID alice = UUID.randomUUID(), rev1 = UUID.randomUUID(), rev2 = UUID.randomUUID();
    private final TextAccess everything = new TextAccess(null, true, true, true);
    private final TextAccess reviewOnly = new TextAccess(null, true, false, false);
    private final TextAccess childOnly = new TextAccess(null, false, false, true);

    private static final class Notices implements TextNotices {
        final List<String> log = new ArrayList<>();

        @Override
        public void appealAnswered(UUID userId, boolean overturned) {
            log.add(overturned ? "appeal-overturned" : "appeal-upheld");
        }

        @Override
        public void reviewOverturned(UUID userId) {
            log.add("review-overturned");
        }
    }

    private static final class Decider implements CaseDecider {
        final List<String> calls = new ArrayList<>();

        @Override
        public void decide(UUID caseId, boolean approve, String reason, UUID adminId) {
            calls.add((approve ? "publish " : "hide ") + caseId);
        }
    }

    private final TextModRig rig = new TextModRig();
    private final Notices notices = new Notices();
    private final Decider decider = new Decider();
    private final TextReviewService review = new TextReviewService(rig.reviews, rig.decisions, rig.strikeService, decider, notices, rig.metrics, rig.clock);
    private final TextAppealService appeal = new TextAppealService(rig.appeals, rig.decisions, rig.reviews, rig.strikeService, decider, notices, rig.metrics, rig.clock);

    /** A stored decision of an item (not advisory), as the pipeline would write it. */
    private DecisionStore.Row decision(UUID user, String action, boolean withReview, String strike, UUID caseId) {
        UUID id = UUID.randomUUID();
        Instant now = rig.clock.instant();
        boolean appealable = Set.of("limit", "hold", "block").contains(action);
        DecisionStore.Row row = new DecisionStore.Row(id, now, user, "comment", "en", action, List.of("score"), 9, null, 0, withReview || action.equals("hold") || action.equals("block"),
                appealable, strike, false, false, "m@1", "c1", new byte[16], "POST_COMMENT", UUID.randomUUID().toString(), 1, caseId, null);
        rig.decisions.insert(row);
        if (withReview) rig.reviews.insert(id, action.equals("escalate") ? 1 : 2, ENGLISH, now, now.plus(Duration.ofDays(30)));
        if (strike.equals("after_review")) rig.strikes.insertPending(user, id, now);
        if (strike.equals("now")) rig.strikes.insertActive(user, id, now, now.plus(Duration.ofDays(90)));
        return row;
    }

    private long reviewId(DecisionStore.Row d) {
        return rig.reviews.findByDecision(d.id()).orElseThrow().id();
    }

    // ───────────── creating an appeal ─────────────

    @Test
    void anAppealNeedsYourOwnAppealableDecisionAndThereIsOnePerDecision() {
        DecisionStore.Row mine = decision(alice, "block", true, "after_review", null);
        long id = appeal.create(alice, mine.id(), "I think this is a mistake");
        assertThat(id).isPositive();
        assertThatThrownBy(() -> appeal.create(alice, mine.id(), null)).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getErrorCode()).isEqualTo("APPEAL_EXISTS");
        });
        DecisionStore.Row other = decision(UUID.randomUUID(), "block", true, "after_review", null);
        assertThatThrownBy(() -> appeal.create(alice, other.id(), null)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        DecisionStore.Row nudge = decision(alice, "nudge", false, "none", null);
        assertThatThrownBy(() -> appeal.create(alice, nudge.id(), null)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        DecisionStore.Row escalated = decision(alice, "escalate", true, "now", null);
        assertThatThrownBy(() -> appeal.create(alice, escalated.id(), null)).as("an escalation is not appealable").isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> appeal.create(alice, UUID.randomUUID(), null)).isInstanceOf(AppException.class);
    }

    @Test
    void theNoteIsAtMostFiveHundredCharactersAndTheAdvisoryAndOldDecisionsAreNotAppealable() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        assertThatThrownBy(() -> appeal.create(alice, d.id(), "x".repeat(501))).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_NOTE"));
        assertThat(appeal.create(alice, d.id(), "é".repeat(500))).isPositive();

        UUID advisoryId = UUID.randomUUID();
        rig.decisions.insert(new DecisionStore.Row(advisoryId, rig.clock.instant(), alice, "comment", "en", "block", List.of("score"), 9, null, 0, true, true, "after_review", false, false,
                "m", "c", new byte[16], null, null, null, null, null));
        assertThatThrownBy(() -> appeal.create(alice, advisoryId, null)).as("a check before posting has nothing to restore").isInstanceOf(AppException.class);

        DecisionStore.Row old = decision(alice, "block", true, "after_review", null);
        rig.clock.advance(Duration.ofDays(31));
        assertThatThrownBy(() -> appeal.create(alice, old.id(), null)).isInstanceOf(AppException.class);
    }

    @Test
    void onlyTheAuthorReadsTheAnswerAndItIsAKeyNotAReason() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        long id = appeal.create(alice, d.id(), null);
        assertThat(appeal.answer(alice, id).answerKey()).isNull();
        assertThat(appeal.answer(alice, id).status()).isEqualTo("open");
        assertThatThrownBy(() -> appeal.answer(UUID.randomUUID(), id)).isInstanceOf(AppException.class);
        appeal.resolve(id, "overturned", null, rev1, everything);
        assertThat(appeal.answer(alice, id).answerKey()).isEqualTo("mod.appealOverturned");
    }

    // ───────────── answering an appeal ─────────────

    @Test
    void anAppealIsAnsweredByADifferentReviewerThanTheFirst() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        review.resolve(reviewId(d), "upheld", null, rev1, everything);                 // rev1 was the first reviewer
        long id = appeal.create(alice, d.id(), null);
        assertThatThrownBy(() -> appeal.resolve(id, "overturned", null, rev1, everything)).isInstanceOfSatisfying(AppException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(e.getErrorCode()).isEqualTo("SAME_REVIEWER");
        });
        assertThat(rig.appeals.find(id).orElseThrow().status()).as("the refusal changed nothing").isEqualTo("open");
        appeal.resolve(id, "overturned", null, rev2, everything);
        assertThat(rig.appeals.find(id).orElseThrow().status()).isEqualTo("overturned");
        assertThatThrownBy(() -> appeal.resolve(id, "upheld", null, rev2, everything)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("ALREADY_RESOLVED"));
    }

    @Test
    void anOverturnCancelsTheStrikeAndTellsTheAuthorButAUpholdKeepsIt() {
        DecisionStore.Row a = decision(alice, "block", true, "after_review", null);
        long ida = appeal.create(alice, a.id(), null);
        appeal.resolve(ida, "overturned", null, rev1, everything);
        assertThat(rig.strikes.findByDecision(a.id()).orElseThrow().state()).isEqualTo("cancelled");
        assertThat(decider.calls).as("a blocked text was never saved: nothing to publish").isEmpty();
        assertThat(notices.log).containsExactly("appeal-overturned");

        DecisionStore.Row b = decision(alice, "block", true, "after_review", null);
        long idb = appeal.create(alice, b.id(), null);
        appeal.resolve(idb, "upheld", null, rev1, everything);
        assertThat(rig.strikes.findByDecision(b.id()).orElseThrow().state()).isEqualTo("active");
        assertThat(rig.strikes.findByDecision(b.id()).orElseThrow().expiresAt()).isEqualTo(rig.clock.instant().plus(Duration.ofDays(90)));
        assertThat(notices.log).endsWith("appeal-upheld");
    }

    @Test
    void anOverturnOfAHeldItemPublishesItThroughTheCase() {
        UUID caseId = UUID.randomUUID();
        DecisionStore.Row held = decision(alice, "hold", true, "after_review", caseId);
        long id = appeal.create(alice, held.id(), null);
        appeal.resolve(id, "overturned", null, rev1, everything);
        assertThat(decider.calls).containsExactly("publish " + caseId);
    }

    @Test
    void aReviewerNeedsTheReviewAbilityAndTheLanguage() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        long id = appeal.create(alice, d.id(), null);
        assertThatThrownBy(() -> appeal.resolve(id, "upheld", null, rev1, new TextAccess(null, false, true, false))).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> appeal.resolve(id, "upheld", null, rev1, new TextAccess(Set.of("ar"), true, false, false))).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> appeal.resolve(id, "maybe", null, rev1, everything)).isInstanceOf(AppException.class);
    }

    @Test
    void theOpenAppealsShowTheTextOnlyWhenACopyExistsAndNeverForChildSafety() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        review.resolve(reviewId(d), "upheld", null, rev1, everything);
        appeal.create(alice, d.id(), "please look again");
        TextAppealService.OpenAppeals page = appeal.open(everything, rev1, null, null, 10);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).text()).isEqualTo(ENGLISH);
        assertThat(page.items().get(0).firstReviewerIsMe()).isTrue();
        assertThat(page.items().get(0).note()).isEqualTo("please look again");
        assertThat(appeal.open(everything, rev2, null, null, 10).items().get(0).firstReviewerIsMe()).isFalse();
        assertThat(appeal.open(new TextAccess(Set.of("ar"), true, false, false), rev2, null, null, 10).items()).as("languages").isEmpty();
        assertThat(appeal.open(childOnly, rev2, null, null, 10).items()).as("no review ability").isEmpty();
    }

    // ───────────── the author's own list ─────────────

    @Test
    void myDecisionsShowsOnlyMineOfTheLastThirtyDaysWithoutTextAndAnEscalationAsABlock() {
        decision(alice, "block", true, "after_review", null);
        decision(alice, "limit", false, "none", null);
        decision(alice, "escalate", true, "now", null);
        decision(alice, "nudge", false, "none", null);
        decision(UUID.randomUUID(), "block", true, "after_review", null);
        TextAppealService.DecisionPage page = appeal.myDecisions(alice, 30, null);
        assertThat(page.items()).hasSize(3);
        assertThat(page.items()).extracting(TextAppealService.Decision::action).containsExactlyInAnyOrder("block", "limit", "block");
        assertThat(page.items()).filteredOn(x -> x.action().equals("block")).extracting(TextAppealService.Decision::appealable).containsExactlyInAnyOrder(true, false);
        assertThat(page.items().toString()).doesNotContain("english");
        rig.clock.advance(Duration.ofDays(31));
        assertThat(appeal.myDecisions(alice, 30, null).items()).isEmpty();
    }

    // ───────────── the review queue ─────────────

    @Test
    void theQueueIsPriorityFirstAndHidesChildSafetyTextAndPagesByCursor() {
        DecisionStore.Row p2 = decision(alice, "block", true, "after_review", null);
        DecisionStore.Row p1 = decision(alice, "escalate", true, "now", null);
        for (int i = 0; i < 3; i++) decision(alice, "hold", true, "after_review", null);
        TextReviewService.QueuePage all = review.queue(everything, null, null, null, 10);
        assertThat(all.items().get(0).priority()).isEqualTo(1);
        assertThat(all.items().get(0).noPreview()).isTrue();
        assertThat(all.items().get(0).text()).isNull();
        assertThat(all.items().get(0).action()).as("an escalation looks like a block").isEqualTo("block");
        assertThat(all.items().get(1).text()).isEqualTo(ENGLISH);
        TextReviewService.QueuePage first = review.queue(everything, null, null, null, 2);
        assertThat(first.nextCursor()).isNotNull();
        TextReviewService.QueuePage second = review.queue(everything, null, null, first.nextCursor(), 10);
        assertThat(second.items()).hasSize(3);
        assertThat(review.queue(reviewOnly, null, null, null, 10).items()).as("priority 1 is for the child-safety list only").allMatch(i -> i.priority() != 1);
        assertThat(review.queue(childOnly, null, null, null, 10).items()).allMatch(i -> i.priority() == 1);
        assertThat(review.queue(new TextAccess(Set.of("ar"), true, false, false), null, null, null, 10).items()).isEmpty();
        assertThat(review.queue(everything, "en", 2, null, 10).items()).isNotEmpty().allMatch(i -> i.priority() == 2);
        assertThat(p1.id()).isNotEqualTo(p2.id());
    }

    @Test
    void upholdingActivatesTheStrikeAndHidesAHeldItemOverturningCancelsAndPublishes() {
        UUID caseId = UUID.randomUUID();
        DecisionStore.Row held = decision(alice, "hold", true, "after_review", caseId);
        review.resolve(reviewId(held), "upheld", null, rev1, reviewOnly);
        assertThat(rig.strikes.findByDecision(held.id()).orElseThrow().state()).isEqualTo("active");
        assertThat(decider.calls).containsExactly("hide " + caseId);

        UUID caseB = UUID.randomUUID();
        DecisionStore.Row heldB = decision(alice, "hold", true, "after_review", caseB);
        review.resolve(reviewId(heldB), "overturned", null, rev1, reviewOnly);
        assertThat(rig.strikes.findByDecision(heldB.id()).orElseThrow().state()).isEqualTo("cancelled");
        assertThat(decider.calls).endsWith("publish " + caseB);
        assertThat(notices.log).containsExactly("review-overturned");

        DecisionStore.Row blocked = decision(alice, "block", true, "after_review", UUID.randomUUID());
        int before = decider.calls.size();
        review.resolve(reviewId(blocked), "overturned", null, rev1, reviewOnly);
        assertThat(decider.calls).as("a block is never published").hasSize(before);
    }

    @Test
    void aReviewIsResolvedOnceAndOnlyByThoseWhoMayOpenIt() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null);
        long id = reviewId(d);
        assertThatThrownBy(() -> review.resolve(id, "upheld", null, rev1, childOnly)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        review.resolve(id, "upheld", "a note", rev1, reviewOnly);
        assertThatThrownBy(() -> review.resolve(id, "overturned", null, rev2, reviewOnly)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("ALREADY_RESOLVED"));
        assertThatThrownBy(() -> review.resolve(999, "upheld", null, rev1, reviewOnly)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThatThrownBy(() -> review.resolve(id, "upheld", "x".repeat(501), rev1, reviewOnly)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("INVALID_NOTE"));
        assertThatThrownBy(() -> review.legalHold(id, true, reviewOnly)).as("only the child-safety list").isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        review.legalHold(id, true, childOnly);
        assertThat(rig.reviews.find(id, false).orElseThrow().legalHold()).isTrue();
    }

    @Test
    void aStrikeGoesAfterTheStrikePeriodOfTheConfig() {
        UUID user = UUID.randomUUID();
        DecisionStore.Row d = decision(user, "hold", true, "after_review", null);
        review.resolve(reviewId(d), "upheld", null, rev1, reviewOnly);
        assertThat(rig.strikeService.activeCount(user)).isEqualTo(1);
        rig.clock.advance(Duration.ofDays(91));
        assertThat(rig.strikeService.activeCount(user)).as("after 90 days it no longer counts").isZero();
    }
}
