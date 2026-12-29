package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.common.exception.ContentRejectedException;
import ak.dev.nibras.app.moderation.text.store.DecisionStore;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wave B call sites over the fakes: names / bio (ProfileTextGate), tags, search, the anonymous sign-up name, the reported-text snapshot. Every one of
 * them is a no-op while its surface is off (the default), and none keeps text in a decision row.
 */
class TextWaveBServiceTest {

    private final UUID alice = UUID.randomUUID();

    private static TextModRig on(String mode) {
        TextModRig r = new TextModRig();
        r.configStore.all(mode, 100);
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        r.settle();
        return r;
    }

    // ───────────── mode off = today ─────────────

    @Test
    void everyWaveBEntryPointDoesNothingWhileTheSurfacesAreOff() {
        TextModRig r = new TextModRig();
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThat(gate.check(alice, "bio", "bio", ENGLISH + " " + WORD_1)).isEqualTo(ProfileTextGate.Verdict.CLEAN);
        assertThat(gate.check(alice, "display_name", "display_name", WORD_1)).isEqualTo(ProfileTextGate.Verdict.CLEAN);
        gate.checkAnonymousName("username", "sid", WORD_1);                                  // does not throw
        assertThat(r.service.decideField(alice, "USER", alice + ":bio", "bio", WORD_1)).isEmpty();
        assertThat(r.service.tagAllowed(alice, "POST", "x", WORD_1)).isTrue();
        assertThat(r.service.peekAction(alice, "search", WORD_1)).isEmpty();
        assertThat(new TextSearchGate(r.service).limited(alice, WORD_1)).isFalse();
        assertThat(r.service.snapshotReported(alice, "CHAT_MESSAGE", "1", "chat", WORD_1)).isFalse();
        assertThat(r.decisions.rows).isEmpty();
        assertThat(r.reviews.items).isEmpty();
        assertThat(r.model.classifyCalls).isZero();
    }

    @Test
    void theMasterSwitchStopsThemAll() {
        TextModRig r = on("lexicon_only");
        r.props.setEnabled(false);
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThat(gate.check(alice, "bio", "bio", WORD_1)).isEqualTo(ProfileTextGate.Verdict.CLEAN);
        assertThat(r.service.tagAllowed(alice, "POST", "x", WORD_1)).isTrue();
        assertThat(r.decisions.rows).isEmpty();
    }

    // ───────────── names and the bio ─────────────

    @Test
    void aBlockedNameIsRefusedWithTheNameKeyAndNothingIsSaved() {
        TextModRig r = on("lexicon_only");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThatThrownBy(() -> gate.check(alice, "display_name", "display_name", "Ordinary " + WORD_1))
                .isInstanceOfSatisfying(ContentRejectedException.class, e -> {
                    assertThat(e.getMessageKey()).isEqualTo("mod.blockName");
                    assertThat(e.getErrorCode()).isEqualTo("CONTENT_REJECTED");
                    assertThat(e.getDecisionId()).isNotNull();
                });
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.entityType()).isEqualTo("USER");
        assertThat(row.entityRef()).isEqualTo(alice + ":display_name");
        assertThat(r.decisions.rows.toString()).as("no text in a decision row").doesNotContain("Ordinary").doesNotContain(WORD_1);
    }

    @Test
    void aCleanNameLeavesOneDecisionAtMostAndPasses() {
        TextModRig r = on("lexicon_only");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThat(gate.check(alice, "display_name", "display_name", "Amina Karim")).isEqualTo(ProfileTextGate.Verdict.CLEAN);
        assertThat(gate.check(alice, "username", "username", "amina_k")).isEqualTo(ProfileTextGate.Verdict.CLEAN);
        assertThat(r.reviews.items).isEmpty();
    }

    @Test
    void aFlaggedBioIsSavedLimitedAndKeepsAReviewCopyForAPerson() {
        TextModRig r = on("lexicon_only");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        ProfileTextGate.Verdict v;
        try {
            v = gate.check(alice, "bio", "bio", ENGLISH + " " + WORD_1);
        } catch (ContentRejectedException e) {
            v = null;
        }
        assertThat(v).as("a bio is limited, not refused, for a hold or a limit").isEqualTo(ProfileTextGate.Verdict.LIMITED);
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.entityRef()).isEqualTo(alice + ":bio");
        assertThat(row.review()).isTrue();
    }

    @Test
    void aFlaggedLocationOrLinkLabelIsRefusedBecauseItHasNoLimitedForm() {
        TextModRig r = on("lexicon_only");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThatThrownBy(() -> gate.check(alice, "bio", "location", "City " + WORD_1)).isInstanceOf(ContentRejectedException.class)
                .satisfies(e -> assertThat(((ContentRejectedException) e).getMessageKey()).isEqualTo("mod.block"));
        assertThatThrownBy(() -> gate.check(alice, "bio", "link_label", WORD_1)).isInstanceOf(ContentRejectedException.class);
    }

    @Test
    void aNameFromSomeoneWithNoAccountIsCheckedWithNoPersonOnTheDecision() {
        TextModRig r = on("lexicon_only");
        ProfileTextGate gate = new ProfileTextGate(r.service);
        assertThatThrownBy(() -> gate.checkAnonymousName("username", "sid-1", WORD_1)).isInstanceOf(ContentRejectedException.class);
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.userId()).isNull();
        assertThat(row.entityType()).isEqualTo("SIGNUP");
        assertThat(r.reviews.items).as("nobody to strike or review").isEmpty();
        assertThat(r.strikes.byDecision).isEmpty();
        gate.checkAnonymousName("username", "sid-2", "amina_k");                              // a clean one passes
    }

    @Test
    void anAnonymousNameOutsideAPartialRolloutIsLeftAlone() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 10);
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        r.settle();
        new ProfileTextGate(r.service).checkAnonymousName("username", "sid", WORD_1);          // a person with no account has no bucket
        assertThat(r.decisions.rows).isEmpty();
    }

    // ───────────── tags ─────────────

    @Test
    void aTagOnTheWordListIsDroppedWithOneTextFreeDecisionAndACleanTagStays() {
        TextModRig r = on("lexicon_only");
        assertThat(r.service.tagAllowed(alice, "POST", "post-1", "peaceful")).isTrue();
        assertThat(r.decisions.rows).isEmpty();
        assertThat(r.service.tagAllowed(alice, "POST", "post-1", WORD_1)).isFalse();
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.surface()).isEqualTo("tag");
        assertThat(row.entityRef()).isEqualTo("post-1");
        assertThat(row.userId()).isEqualTo(null);
        assertThat(r.decisions.rows.toString()).doesNotContain(WORD_1);
        assertThat(r.reviews.items).isEmpty();
    }

    // ───────────── search ─────────────

    @Test
    void aLimitedQueryIsDetectedWithNothingWrittenAndNoModelCall() {
        TextModRig r = on("enforce");
        r.model.score = 0.99;
        TextSearchGate gate = new TextSearchGate(r.service);
        assertThat(gate.limited(alice, "plain words about travel")).isFalse();
        assertThat(gate.limited(alice, "words " + WORD_1)).isTrue();
        assertThat(r.decisions.rows).as("a query is never stored").isEmpty();
        assertThat(r.reviews.items).isEmpty();
        assertThat(r.model.classifyCalls).as("the word list only, on a keystroke").isZero();
        assertThat(gate.limited(null, "words " + WORD_1)).as("a guest too").isTrue();
        assertThat(gate.limited(alice, null)).isFalse();
    }

    // ───────────── a report ─────────────

    @Test
    void aReportedChatTextKeepsAReviewCopyForThirtyDaysAtMostAndAsksForARescan() {
        TextModRig r = on("lexicon_only");
        assertThat(r.service.snapshotReported(alice, "CHAT_MESSAGE", "123", "chat", ENGLISH)).isTrue();
        DecisionStore.Row row = r.decisions.only();
        assertThat(row.entityType()).isEqualTo("CHAT_MESSAGE");
        assertThat(row.review()).isTrue();
        assertThat(r.reviews.items.values()).hasSize(1);
        var review = r.reviews.items.values().iterator().next();
        assertThat(review.text()).isEqualTo(ENGLISH);
        assertThat(review.expiresAt()).isBeforeOrEqualTo(review.createdAt().plus(java.time.Duration.ofDays(30)));
        assertThat(r.rescans).hasSize(1);
        assertThat(r.decisions.rows.toString()).as("no text in a decision row").doesNotContain("ordinary english");
    }

    @Test
    void withoutAReportAChatTextKeepsNoCopyAtAll() {
        TextModRig r = on("lexicon_only");
        r.service.evaluate(r.chat(alice, ENGLISH), false);
        assertThat(r.reviews.items).isEmpty();
    }

    // ───────────── no text anywhere ─────────────

    @Test
    void noWaveBEntryPointLeavesTextAWordOrAnIdInALogAMetricOrADecisionRow() {
        ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("ak.dev.nibras.app.moderation.text");
        ch.qos.logback.classic.Level before = root.getLevel();
        root.setLevel(ch.qos.logback.classic.Level.TRACE);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> app = new ch.qos.logback.core.read.ListAppender<>();
        app.start();
        root.addAppender(app);
        try {
            TextModRig r = on("lexicon_only");
            ProfileTextGate gate = new ProfileTextGate(r.service);
            String secret = ENGLISH + " " + WORD_1 + " uniquemarker";
            try { gate.check(alice, "bio", "bio", secret); } catch (ContentRejectedException ignored) { }
            try { gate.check(alice, "display_name", "display_name", "uniquemarker " + WORD_1); } catch (ContentRejectedException ignored) { }
            try { gate.checkAnonymousName("username", "sid-9", WORD_1 + "uniquemarker"); } catch (ContentRejectedException ignored) { }
            r.service.tagAllowed(alice, "POST", "p-1", WORD_1);
            r.service.peekAction(alice, "search", secret);
            r.service.snapshotReported(alice, "CHAT_MESSAGE", "55", "chat", secret);
            r.decisions.failInsert = true;                                           // the failure paths log too
            r.service.decideField(alice, "USER", alice + ":bio", "bio", secret);
            r.service.tagAllowed(alice, "POST", "p-2", WORD_1);

            String logs = String.join("\n", app.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList());
            String meters = r.registry.getMeters().stream().map(m -> m.getId().toString()).reduce("", (a, b) -> a + "\n" + b);
            String rows = r.decisions.rows.toString();
            for (String bad : new String[]{"uniquemarker", WORD_1, "ordinary english", alice.toString()}) {
                assertThat(logs).as("logs must not contain " + bad).doesNotContain(bad);
                assertThat(meters).as("metrics must not contain " + bad).doesNotContain(bad);
            }
            assertThat(rows).as("decision rows must not contain the text or the word").doesNotContain("uniquemarker").doesNotContain(WORD_1).doesNotContain("ordinary english");
            assertThat(app.list.stream().filter(e -> e.getThrowableProxy() != null)).as("no stack trace").isEmpty();
        } finally {
            root.detachAppender(app);
            root.setLevel(before);
        }
    }
}
