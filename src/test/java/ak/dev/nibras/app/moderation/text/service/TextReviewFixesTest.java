package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.TextItemRelease;
import ak.dev.nibras.app.moderation.text.job.TextModJobs;
import ak.dev.nibras.app.moderation.text.store.ConfigStore;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.store.ReviewStore;
import ak.dev.nibras.app.moderation.text.store.StrikeStore;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** One regression test per finding of docs/moderation/REVIEW_BACKEND.md that was fixed in the backend (M1 to M10 and the LOWs). Placeholder words only. */
class TextReviewFixesTest {

    private final UUID alice = UUID.randomUUID(), rev1 = UUID.randomUUID(), rev2 = UUID.randomUUID();
    private final TextAccess everything = new TextAccess(null, true, true, true);
    private final TextAccess childOnly = new TextAccess(null, false, false, true);
    private final TextAccess reviewOnly = new TextAccess(null, true, false, false);

    private final TextModRig rig = new TextModRig();
    private final List<String> decided = new ArrayList<>();
    private final CaseDecider decider = (c, approve, reason, admin) -> decided.add((approve ? "publish " : "hide ") + c);
    private final TextNotices notices = new TextNotices() {
        @Override
        public void appealAnswered(UUID userId, boolean overturned) {
        }

        @Override
        public void reviewOverturned(UUID userId) {
        }
    };
    private final TextReviewService review = new TextReviewService(rig.reviews, rig.decisions, rig.strikeService, decider, notices, rig.metrics, rig.clock);
    private final TextAppealService appeal = new TextAppealService(rig.appeals, rig.decisions, rig.reviews, rig.strikeService, decider, notices, rig.metrics, rig.clock);

    private DecisionStore.Row decision(UUID user, String action, boolean withReview, String strike, UUID caseId, String ref) {
        UUID id = UUID.randomUUID();
        Instant now = rig.clock.instant();
        boolean appealable = java.util.Set.of("limit", "hold", "block").contains(action);
        DecisionStore.Row row = new DecisionStore.Row(id, now, user, "comment", "en", action, List.of("score"), 9, null, 0, withReview || action.equals("hold") || action.equals("block"),
                appealable, strike, false, false, "m@1", "c1", new byte[16], "POST_COMMENT", ref, 1, caseId, null);
        rig.decisions.insert(row);
        if (withReview) rig.reviews.insert(id, action.equals("escalate") ? 1 : 2, ENGLISH, now, now.plus(Duration.ofDays(30)));
        if (strike.equals("after_review")) rig.strikes.insertPending(user, id, now);
        if (strike.equals("now")) rig.strikes.insertActive(user, id, now, now.plus(Duration.ofDays(90)));
        return row;
    }

    private long reviewId(DecisionStore.Row d) {
        return rig.reviews.findByDecision(d.id()).orElseThrow().id();
    }

    private void enforce() {
        rig.configStore.all("enforce", 100);
        rig.settle();
    }

    // ───────────── M1: names never earn a strike ─────────────

    @Test
    void aHeldOrBlockedNameNeverEarnsAStrikeEvenWhenTheRulesSayAfterReview() {
        enforce();
        rig.model.score = 0.8;                       // the identity hold band: the ported rule says "hold, strike after review" here
        for (String surface : List.of("username", "display_name")) {
            var v = rig.service.decideField(alice, "USER", alice + ":" + surface, surface, "a perfectly ordinary english name for the check");
            assertThat(v).isPresent();
            assertThat(v.get().action()).as(surface).isEqualTo("hold");
        }
        assertThat(rig.decisions.rows.values()).allSatisfy(d -> assertThat(d.strike()).isEqualTo("none"));
        assertThat(rig.strikes.byDecision).as("no strike row for a name").isEmpty();
    }

    @Test
    void aChildSafetyHitOnANameStillEscalatesWithAStrikeNowAsTheBriefSays() {
        enforce();
        rig.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        rig.settle();
        var v = rig.service.decideField(alice, "USER", alice + ":username", "username", "x " + WORD_1);
        assertThat(v.get().action()).isEqualTo("escalate");
        assertThat(rig.strikes.byDecision.values()).hasSize(1).allSatisfy(s -> assertThat(s.state()).isEqualTo("active"));
    }

    @Test
    void theNightlyNameRecheckMakesAReviewButNeverAStrikeForAnOldName() {
        enforce();
        rig.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        rig.settle();
        assertThat(rig.service.recheckName(alice, "username", "old " + WORD_1)).isTrue();
        assertThat(rig.reviews.items.values()).hasSize(1).allSatisfy(i -> assertThat(i.priority()).isEqualTo(1));
        assertThat(rig.strikes.byDecision).as("a word-list change must not punish a name chosen long ago").isEmpty();
    }

    // ───────────── M2: one item, one strike, one open review ─────────────

    @Test
    void aSecondLookAtTheSameItemAddsNoSecondStrikeAndNoSecondOpenReview() {
        enforce();
        rig.model.score = 0.95;
        ModerationSubmission sub = rig.comment(alice, ENGLISH);
        var first = rig.service.evaluate(sub, false);
        assertThat(first.worst().action()).isEqualTo("hold");
        assertThat(rig.strikes.byDecision).hasSize(1);
        assertThat(rig.reviews.items).hasSize(1);
        String ref = sub.entityRef();
        for (int i = 0; i < 3; i++) assertThat(rig.service.snapshotReported(alice, "POST_COMMENT", ref, "comment", ENGLISH)).isTrue();   // three reporters
        rig.service.evaluate(sub, false);                                                                                                 // and a rescan-like repeat
        assertThat(rig.strikes.byDecision).as("still one strike").hasSize(1);
        assertThat(rig.reviews.items).as("still one open review").hasSize(1);
        assertThat(rig.decisions.rows).as("every look is still a decision row").hasSizeGreaterThan(3);
    }

    @Test
    void anEscalationOnAnItemWithAPendingStrikeActivatesThatStrikeAndGetsItsOwnPriorityOneReview() {
        enforce();
        rig.model.score = 0.95;
        ModerationSubmission sub = rig.comment(alice, ENGLISH);
        rig.service.evaluate(sub, false);
        assertThat(rig.strikes.byDecision.values()).singleElement().satisfies(s -> assertThat(s.state()).isEqualTo("pending"));
        rig.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        rig.settle();
        rig.service.snapshotReported(alice, "POST_COMMENT", sub.entityRef(), "comment", ENGLISH + " " + WORD_1);
        assertThat(rig.strikes.byDecision.values()).singleElement().satisfies(s -> assertThat(s.state()).as("child safety is strike now").isEqualTo("active"));
        assertThat(rig.reviews.items.values()).extracting(ReviewStore.Item::priority).containsExactlyInAnyOrder(2, 1);
    }

    // ───────────── M3: an escalated review stays in the queue ─────────────

    @Test
    void anEscalatedReviewStaysInTheQueueAtPriorityOneForChildSafetyAndIsAnsweredByAnotherPerson() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null, "item-1");
        long id = reviewId(d);
        review.resolve(id, "escalated", null, rev1, everything);
        assertThat(rig.reviews.items.get(id).status()).isEqualTo("escalated");
        assertThat(rig.reviews.items.get(id).priority()).isEqualTo(1);
        assertThat(rig.strikes.findByDecision(d.id()).get().state()).as("the strike is as it was").isEqualTo("pending");
        assertThat(review.queue(childOnly, null, null, null, 20).items()).extracting(TextReviewService.QueueItem::id).contains(String.valueOf(id));
        assertThat(review.queue(reviewOnly, null, null, null, 20).items()).as("not for an ordinary reviewer").isEmpty();
        assertThat(review.queue(childOnly, null, null, null, 20).items().get(0).noPreview()).isTrue();

        assertThatThrownBy(() -> review.resolve(id, "upheld", null, rev1, everything)).isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("SAME_REVIEWER"));
        assertThatThrownBy(() -> review.resolve(id, "escalated", null, rev2, everything)).isInstanceOf(AppException.class);
        assertThatThrownBy(() -> review.resolve(id, "upheld", null, rev2, reviewOnly)).isInstanceOf(AppException.class);
        review.resolve(id, "upheld", null, rev2, childOnly);
        assertThat(rig.reviews.items.get(id).status()).isEqualTo("upheld");
        assertThat(rig.strikes.findByDecision(d.id()).get().state()).isEqualTo("active");
        assertThat(review.queue(childOnly, null, null, null, 20).items()).isEmpty();
    }

    @Test
    void thePurgeNeverDeletesAnEscalatedOrAnUnansweredHoldItOnlyScrubsTheText() {
        DecisionStore.Row hold = decision(alice, "hold", true, "after_review", null, "item-2");
        DecisionStore.Row esc = decision(alice, "block", true, "after_review", null, "item-3");
        review.resolve(reviewId(esc), "escalated", null, rev1, everything);
        rig.clock.advance(Duration.ofDays(31));
        rig.reviews.now = rig.clock.instant();
        rig.reviews.purgeExpired(rig.clock.instant());
        assertThat(rig.reviews.findByDecision(hold.id())).isPresent();
        assertThat(rig.reviews.findByDecision(esc.id())).isPresent();
        assertThat(rig.reviews.find(reviewId(hold), true).get().text()).isEqualTo("-");
        assertThat(review.queue(everything, null, null, null, 20).items()).as("both are still in the queue, without a text").hasSize(2)
                .allSatisfy(i -> assertThat(i.noPreview() || "-".equals(i.text())).isTrue());
    }

    // ───────────── M4: nobody judges their own text ─────────────

    @Test
    void aReviewerCannotAnswerAReviewOrAnAppealAboutTheirOwnText() {
        DecisionStore.Row d = decision(rev1, "hold", true, "after_review", UUID.randomUUID(), "item-4");
        assertThatThrownBy(() -> review.resolve(reviewId(d), "overturned", null, rev1, everything))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("OWN_ITEM"));
        assertThat(rig.reviews.items.get(reviewId(d)).status()).isEqualTo("open");
        assertThat(rig.strikes.findByDecision(d.id()).get().state()).isEqualTo("pending");
        long appealId = appeal.create(rev1, d.id(), "mine");
        assertThatThrownBy(() -> appeal.resolve(appealId, "overturned", null, rev1, everything))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("OWN_ITEM"));
        assertThat(decided).isEmpty();
        appeal.resolve(appealId, "overturned", null, rev2, everything);                                   // somebody else can
        assertThat(decided).hasSize(1);
    }

    // ───────────── M5: the answer and the strike are one unit; an appeal closes the open review ─────────────

    /** An Atomic that undoes what the review store did when the work throws (what a database transaction does). */
    private Atomic undoing() {
        return work -> {
            Map<Long, ReviewStore.Item> before = new LinkedHashMap<>(rig.reviews.items);
            try {
                work.run();
            } catch (RuntimeException e) {
                rig.reviews.items.clear();
                rig.reviews.items.putAll(before);
                throw e;
            }
        };
    }

    @Test
    void ifTheStrikeChangeFailsTheReviewStaysOpenSoARetryWorks() {
        DecisionStore.Row d = decision(alice, "block", true, "after_review", null, "item-5");
        long id = reviewId(d);
        boolean[] fail = {true};
        TextStrikeService flaky = new TextStrikeService(rig.strikes, rig.config, rig.clock) {
            @Override
            public boolean overturned(UUID decisionId) {
                if (fail[0]) throw new IllegalStateException("db blip");
                return super.overturned(decisionId);
            }
        };
        TextReviewService svc = new TextReviewService(rig.reviews, rig.decisions, flaky, decider, notices, rig.metrics, rig.clock);
        svc.setAtomic(undoing());
        assertThatThrownBy(() -> svc.resolve(id, "overturned", null, rev1, everything)).isInstanceOf(IllegalStateException.class);
        assertThat(rig.reviews.items.get(id).status()).as("not closed by a half-done answer").isEqualTo("open");
        fail[0] = false;
        svc.resolve(id, "overturned", null, rev1, everything);
        assertThat(rig.reviews.items.get(id).status()).isEqualTo("overturned");
        assertThat(rig.strikes.findByDecision(d.id()).get().state()).isEqualTo("cancelled");
    }

    @Test
    void anAppealThatOverturnsAHoldClosesTheOpenReviewSoNobodyCanHideTheItemAgain() {
        UUID caseId = UUID.randomUUID();
        DecisionStore.Row d = decision(alice, "hold", true, "after_review", caseId, "item-6");
        long reviewId = reviewId(d);
        long appealId = appeal.create(alice, d.id(), null);
        appeal.resolve(appealId, "overturned", null, rev1, everything);
        assertThat(decided).containsExactly("publish " + caseId);
        assertThat(rig.reviews.items.get(reviewId).status()).isEqualTo("overturned");
        assertThatThrownBy(() -> review.resolve(reviewId, "upheld", null, rev2, everything))
                .isInstanceOfSatisfying(AppException.class, e -> assertThat(e.getErrorCode()).isEqualTo("ALREADY_RESOLVED"));
        assertThat(decided).as("never hidden again").containsExactly("publish " + caseId);
    }

    // ───────────── M6: stop everything ─────────────

    @Test
    void stopEverythingNeverSwitchesOnASurfaceThatWasOffAndKeepsTheRollout() {
        rig.configStore.set("comment", "enforce", 20);
        rig.configStore.set("bio", "shadow", 5);
        rig.configStore.set("chat", "off", 0);
        rig.config.stopEverything(rev1);
        Map<String, ConfigStore.Surface> s = rig.configStore.snap.surfaces();
        assertThat(s.get("comment").mode()).isEqualTo("lexicon_only");
        assertThat(s.get("comment").rolloutPercent()).isEqualTo(20);
        assertThat(s.get("bio").mode()).isEqualTo("lexicon_only");
        assertThat(s.get("chat").mode()).as("off stays off").isEqualTo("off");
        assertThat(s.get("search").mode()).isEqualTo("off");
    }

    @Test
    void lexiconOnlyHonoursTheRolloutLikeEnforceDoesSoStopEverythingDoesNotWidenIt() {
        rig.configStore.set("comment", "enforce", 30);
        rig.config.stopEverything(rev1);
        rig.settle();
        List<UUID> people = java.util.stream.IntStream.range(0, 400).mapToObj(i -> UUID.randomUUID()).toList();
        long inside = people.stream().filter(u -> rig.config.effectiveMode("comment", u, false).equals("lexicon_only")).count();
        long outside = people.stream().filter(u -> rig.config.effectiveMode("comment", u, false).equals("shadow")).count();
        assertThat(inside).isBetween(60L, 190L);                          // about 30 percent of 400
        assertThat(inside + outside).isEqualTo(400);
        assertThat(rig.config.effectiveMode("comment", UUID.randomUUID(), true)).as("staff are always inside").isEqualTo("lexicon_only");
    }

    @Test
    void aConcurrentEditIsRetriedOnceAndASecondCollisionIsAStaleNotAFailure() {
        for (boolean always : new boolean[]{false, true}) {
            TextModFakes.Config store = new TextModFakes.Config() {
                int calls;

                @Override
                public long save(long expectedVersion, Snapshot next, UUID by, String beforeJson, String afterJson, Instant now) {
                    if (always || calls++ == 0) {
                        snap = new Snapshot(snap.version() + 1, snap.thresholdsJson(), snap.guardEnabled(), snap.guardAllUncovered(), snap.guardFrom(), snap.strikeDays(), snap.surfaces(), now, by);
                        return -1;                                           // somebody else saved first
                    }
                    return super.save(expectedVersion, next, by, beforeJson, afterJson, now);
                }
            };
            store.set("comment", "enforce", 100);
            TextConfigService svc = new TextConfigService(store, rig.props, rig.mapper, rig.clock);
            if (always) assertThatThrownBy(() -> svc.stopEverything(rev1)).isInstanceOf(TextConfigService.Stale.class);
            else {
                svc.stopEverything(rev1);
                assertThat(store.snap.surfaces().get("comment").mode()).isEqualTo("lexicon_only");
            }
        }
    }

    // ───────────── M8: the rescan sweep reads on, page after page ─────────────

    @Test
    void theRescanSweepReadsMoreThanOnePageAndLooksBackThreeDays() {
        List<String> asked = new ArrayList<>();
        Instant t = rig.clock.instant();
        for (int i = 0; i < 1200; i++) {
            rig.decisions.insert(new DecisionStore.Row(UUID.randomUUID(), t.plusMillis(i), alice, "comment", "en", "allow", List.of("no_score"), null, null, 0, false, false, "none", false, true,
                    "m", "c", new byte[16], "POST_COMMENT", "ref-" + i, null, null, null));
        }
        rig.clock.advance(Duration.ofDays(2));
        TextModJobs jobs = new TextModJobs(mock(ak.dev.nibras.app.admin.ops.JobPauseRegistry.class), mock(ak.dev.nibras.app.admin.ops.JobRunRecorder.class),
                rig.reviews, rig.decisions, rig.service, (type, ref, id) -> asked.add(ref), rig.props, rig.metrics, mock(org.springframework.jdbc.core.JdbcTemplate.class)).withClock(rig.clock);
        assertThat(jobs.rescanSweep()).as("not capped at 500").isEqualTo(1200);
        assertThat(asked).doesNotHaveDuplicates().hasSize(1200);
    }

    // ───────────── M10: a release undoes only what v2 set ─────────────

    @Test
    void aBlockedEditThatWasNeverAppliedIsNotReleasedAndASupersededDecisionIsNotEither() {
        RescanEffect effect = mock(RescanEffect.class);
        when(effect.supports("POST")).thenReturn(true);
        @SuppressWarnings("unchecked") ObjectProvider<RescanEffect> effects = mock(ObjectProvider.class);
        when(effects.orderedStream()).thenAnswer(i -> java.util.stream.Stream.of(effect));
        TextItemRelease release = new TextItemRelease(effects, rig.decisions);

        DecisionStore.Row blockedEdit = post("block", "post-1", rig.clock.instant());
        assertThat(release.release(blockedEdit)).as("a blocked edit never changed the post").isFalse();
        verify(effect, never()).release(any(), any(), any());

        DecisionStore.Row raised = post("hold", "post-2", rig.clock.instant());
        rig.decisions.markRaised(raised.id());
        assertThat(release.release(raised)).as("a late hold the rescan lane raised").isTrue();
        verify(effect).release("POST", "post-2", "hold");

        DecisionStore.Row older = post("hold", "post-3", rig.clock.instant());
        rig.decisions.markRaised(older.id());
        post("limit", "post-3", rig.clock.instant().plusSeconds(5));                                       // a newer decision about the same post
        assertThat(release.release(older)).as("a newer decision supersedes it").isFalse();

        DecisionStore.Row lim = post("limit", "post-4", rig.clock.instant());
        assertThat(release.release(lim)).as("the newest decision's limit can be lifted").isTrue();
    }

    private DecisionStore.Row post(String action, String ref, Instant at) {
        DecisionStore.Row row = new DecisionStore.Row(UUID.randomUUID(), at, alice, "caption", "en", action, List.of("score"), 9, null, 0, true, java.util.Set.of("limit", "hold", "block").contains(action), "none", false,
                false, "m", "c", new byte[16], "POST", ref, null, null, null);
        rig.decisions.insert(row);
        return row;
    }

    // ───────────── LOW 3 / LOW 5 ─────────────

    @Test
    void aWordListTermOver80IsRefusedAsTermNotAFiveHundred() {
        assertThat(LexiconService.validateEntry(new LexiconService.NewEntry("a".repeat(80).replace("a", "ab").substring(0, 80), "any", "profanity", 1, "word"))).isNull();
        assertThat(LexiconService.validateEntry(new LexiconService.NewEntry("abcdefghij".repeat(9), "any", "profanity", 1, "word"))).isEqualTo("term");
    }

    @Test
    void theNightlyPurgeClearsAppealNotesOlderThan30DaysAndKeepsTheRest() {
        org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(jdbc.update(Mockito.contains("mod_text_appeal"), any(Object[].class))).thenReturn(4);
        TextModJobs jobs = new TextModJobs(mock(ak.dev.nibras.app.admin.ops.JobPauseRegistry.class), mock(ak.dev.nibras.app.admin.ops.JobRunRecorder.class),
                rig.reviews, rig.decisions, rig.service, (t, r, id) -> { }, rig.props, rig.metrics, jdbc).withClock(rig.clock);
        assertThat(jobs.purge()).isEqualTo(4);
        verify(jdbc).update(Mockito.contains("SET note = NULL"), any(Object[].class));
    }

    @SuppressWarnings("unused")
    private static StrikeStore.Row unused() {
        return null;
    }
}
