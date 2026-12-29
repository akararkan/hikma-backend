package ak.dev.nibras.app.moderation.text.job;

import ak.dev.nibras.app.admin.ops.JobPauseRegistry;
import ak.dev.nibras.app.admin.ops.JobRunRecorder;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.config.TextModProperties;
import ak.dev.nibras.app.moderation.text.erase.TextModErasureSteps;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import ak.dev.nibras.app.moderation.text.service.TextModelRigAccess;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** The nightly purge, the rescan lane (never lowers an action, idempotent, never throws into the writer) and the erasure of one person. */
class TextJobsErasureRescanTest {

    private final UUID alice = UUID.randomUUID(), bob = UUID.randomUUID();

    private static TextModelRigAccess rig() {
        TextModelRigAccess r = new TextModelRigAccess();
        r.enforce();
        return r;
    }

    // ───────────── the jobs ─────────────

    @Test
    void thePurgeDeletesExpiredCopiesButNeverALegalHoldAndTheOldTextPurgeIsOffByDefault() {
        TextModelRigAccess r = rig();
        r.score(0.99);
        UUID a = r.saveReviewed(alice), b = r.saveReviewed(alice);
        long reviewA = r.reviewOf(a), reviewB = r.reviewOf(b);
        r.reviews().setLegalHold(reviewB, true);
        r.advance(Duration.ofDays(31));
        JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
        TextModProperties props = new TextModProperties();
        TextModJobs jobs = new TextModJobs(Mockito.mock(JobPauseRegistry.class), Mockito.mock(JobRunRecorder.class), r.reviews(), r.decisions(), r.service(), (t, ref, id) -> { }, props, r.metrics(), jdbc).withClock(r.clock());
        assertThat(props.legacyCaseTextPurgeOn()).as("off by default").isFalse();
        jobs.purge();
        // review fix M8: an unanswered hold/block (priority 2) is NOT deleted when its copy expires: the row stays in the queue, the text is gone
        assertThat(r.reviews().find(reviewA, true)).as("unanswered, so it stays").isPresent();
        assertThat(r.reviews().find(reviewA, true).get().text()).as("but the copy is scrubbed").isEqualTo("-");
        assertThat(r.reviews().find(reviewB, false)).as("a legal hold stays").isPresent();
        Mockito.verify(jdbc, Mockito.never()).update(Mockito.contains("moderation_case_fields"), Mockito.any(Object[].class));       // the old raw text was not touched
        assertThat(jobs.purge()).as("a second run finds nothing: idempotent").isZero();
        r.reviews().resolve(reviewA, "upheld", UUID.randomUUID(), r.clock().instant());
        jobs.purge();
        assertThat(r.reviews().find(reviewA, false)).as("an ANSWERED copy that expired is deleted").isEmpty();
    }

    @Test
    void theLegacyPurgeRunsOnlyWhenSwitchedOnByEitherSpelling() {
        for (int how = 0; how < 2; how++) {
            TextModelRigAccess r = rig();
            JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
            TextModProperties props = new TextModProperties();
            if (how == 0) props.setPurgeLegacyCaseText(true);
            else props.getPurge().setLegacyCaseText(true);
            TextModJobs jobs = new TextModJobs(Mockito.mock(JobPauseRegistry.class), Mockito.mock(JobRunRecorder.class), r.reviews(), r.decisions(), r.service(), (t, ref, id) -> { }, props, r.metrics(), jdbc);
            jobs.purge();
            Mockito.verify(jdbc).update(Mockito.contains("moderation_case_fields"), Mockito.any(Object[].class));
        }
    }

    @Test
    void aPausedJobDoesNothing() {
        TextModelRigAccess r = rig();
        JobPauseRegistry pause = Mockito.mock(JobPauseRegistry.class);
        JobRunRecorder recorder = Mockito.mock(JobRunRecorder.class);
        Mockito.when(pause.isPaused(Mockito.anyString())).thenReturn(true);
        TextModJobs jobs = new TextModJobs(pause, recorder, r.reviews(), r.decisions(), r.service(), (t, ref, id) -> { }, new TextModProperties(), r.metrics(), Mockito.mock(JdbcTemplate.class));
        jobs.scheduledPurge();
        jobs.scheduledNameRecheck();
        jobs.scheduledRescanSweep();
        Mockito.verifyNoInteractions(recorder);
        assertThat(JobPauseRegistry.PAUSABLE).contains(TextModJobs.PURGE, TextModJobs.NAME_RECHECK, TextModJobs.RESCAN_SWEEP);
    }

    @Test
    void theSweepSendsOnlyOldEnoughUnfinishedItemsToTheLane() {
        TextModelRigAccess r = rig();
        r.modelThrows();
        r.saveReviewed(alice);                                                      // a decision with a lost score: rescan = true
        r.advance(Duration.ofMinutes(5));
        List<String> sent = new java.util.ArrayList<>();
        TextModJobs jobs = new TextModJobs(Mockito.mock(JobPauseRegistry.class), Mockito.mock(JobRunRecorder.class), r.reviews(), r.decisions(), r.service(), (t, ref, id) -> sent.add(id.toString()),
                new TextModProperties(), r.metrics(), Mockito.mock(JdbcTemplate.class)).withClock(r.clock());
        assertThat(jobs.rescanSweep()).isEqualTo(1);
        assertThat(sent).hasSize(1);
    }

    // ───────────── the lane ─────────────

    @Test
    void thePublisherNeverThrowsIntoTheWriterAndOnlySendsTheReferenceNotTheText() {
        RabbitTemplate rabbit = Mockito.mock(RabbitTemplate.class);
        Mockito.doThrow(new IllegalStateException("broker down")).when(rabbit).send(Mockito.anyString(), Mockito.anyString(), Mockito.any(org.springframework.amqp.core.Message.class));
        TextRescanPublisher p = new TextRescanPublisher(rabbit, new com.fasterxml.jackson.databind.ObjectMapper(), new ak.dev.nibras.app.moderation.text.service.TextModMetrics(new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));
        assertThatCode(() -> p.request("POST_COMMENT", "ref1", UUID.randomUUID())).doesNotThrowAnyException();
        assertThatCode(() -> p.request(null, null, null)).doesNotThrowAnyException();
        assertThat(TextRescanQueueConfig.KEY).isEqualTo("modtext.rescan").doesNotStartWith("moderation.");
        assertThat(TextRescanQueueConfig.QUEUE).isEqualTo("irc.queue.modtext.rescan");
    }

    @Test
    void aRescanRaisesAnActionButNeverLowersOneAndIsIdempotent() {
        TextModelRigAccess r = rig();
        r.modelThrows();
        UUID lost = r.saveReviewed(alice);                                         // allow, score lost, rescan wanted
        DecisionStore.Row before = r.decisions().find(lost).orElseThrow();
        assertThat(before.rescan()).isTrue();
        assertThat(before.action()).isEqualTo("allow");

        java.util.concurrent.atomic.AtomicReference<String> text = new java.util.concurrent.atomic.AtomicReference<>("an ordinary sentence of enough length to be classified here");
        RescanSource source = new RescanSource() {
            @Override
            public boolean supports(String t) {
                return true;
            }

            @Override
            public Optional<Item> load(String t, String ref) {
                return Optional.of(new Item(ModerationSubmission.of(ModeratedEntityType.valueOf(t), ref, alice).field("body", text.get()), false));
            }
        };
        List<String> raised = new java.util.ArrayList<>();
        RescanEffect effect = new RescanEffect() {
            @Override
            public boolean supports(String t) {
                return true;
            }

            @Override
            public void raise(String t, String ref, TextModerationService.Verdict v) {
                raised.add(v.action());
            }
        };
        TextRescanService svc = new TextRescanService(r.decisions(), r.service(), List.of(source), List.of(effect), r.metrics());

        assertThat(svc.rescan(lost)).as("the model is still down: nothing changes, asked again later").isEqualTo(TextRescanService.Outcome.UNCHANGED);
        assertThat(r.decisions().find(lost).orElseThrow().rescan()).isTrue();

        r.modelWorks();
        r.score(0.01);
        assertThat(svc.rescan(lost)).as("a clean score closes it").isEqualTo(TextRescanService.Outcome.CLOSED);
        assertThat(r.decisions().find(lost).orElseThrow().action()).isEqualTo("allow");
        assertThat(svc.rescan(lost)).as("idempotent").isEqualTo(TextRescanService.Outcome.NOT_NEEDED);

        r.modelThrows();
        UUID second = r.saveReviewed(alice);
        r.modelWorks();
        r.score(0.99);
        assertThat(svc.rescan(second)).isEqualTo(TextRescanService.Outcome.RAISED);
        assertThat(raised).containsExactly("block");
        assertThat(svc.rescan(UUID.randomUUID())).isEqualTo(TextRescanService.Outcome.GONE);

        // a stored block is never lowered by a clean rescan
        UUID blocked = r.saveReviewed(alice, 0.99, true);
        r.score(0.01);
        assertThat(svc.rescan(blocked)).isNotEqualTo(TextRescanService.Outcome.RAISED);
        assertThat(r.decisions().find(blocked).orElseThrow().action()).isEqualTo("block");
    }

    // ───────────── erasure ─────────────

    @Test
    void erasingAPersonRemovesTheirDecisionsReviewsAppealsAndStrikesAndNobodyElses() {
        TextModelRigAccess r = rig();
        r.score(0.99);
        UUID a = r.saveReviewed(alice), b = r.saveReviewed(bob);
        r.appeal(alice, a);
        Instant t = Instant.now();
        TextModProperties props = new TextModProperties();
        TextModErasureSteps.erase(alice, r.reviews(), r.appealStore(), r.strikes(), r.decisions(), null, props);
        assertThat(r.decisions().find(a)).isEmpty();
        assertThat(r.reviews().findByDecision(a)).isEmpty();
        assertThat(r.appealStore().findByDecision(a)).isEmpty();
        assertThat(r.strikes().findByDecision(a)).isEmpty();
        assertThat(r.decisions().find(b)).as("somebody else's stays").isPresent();
        assertThat(r.reviews().findByDecision(b)).isPresent();
        assertThat(r.strikes().findByDecision(b)).isPresent();
        assertThat(t).isNotNull();
    }

    @Test
    void aLegalHoldCopySurvivesErasureAndTheLegacyTextIsClearedOnlyWhenTheSwitchIsOn() {
        TextModelRigAccess r = rig();
        r.score(0.99);
        UUID a = r.saveReviewed(alice);
        r.reviews().setLegalHold(r.reviewOf(a), true);
        JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
        TextModProperties props = new TextModProperties();
        TextModErasureSteps.erase(alice, r.reviews(), r.appealStore(), r.strikes(), r.decisions(), jdbc, props);
        assertThat(r.reviews().findByDecision(a)).as("a lawyer's hold is kept").isPresent();
        Mockito.verifyNoInteractions(jdbc);
        props.setPurgeLegacyCaseText(true);
        TextModErasureSteps.erase(alice, r.reviews(), r.appealStore(), r.strikes(), r.decisions(), jdbc, props);
        Mockito.verify(jdbc).update(Mockito.contains("moderation_case_fields"), Mockito.any(Object[].class));
    }
}
