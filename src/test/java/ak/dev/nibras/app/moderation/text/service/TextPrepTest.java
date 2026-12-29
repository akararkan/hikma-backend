package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.text.rules.TextMod;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static ak.dev.nibras.app.moderation.text.service.TextModFakes.WORD_1;
import static ak.dev.nibras.app.moderation.text.service.TextModRig.ENGLISH;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review fixes H1 and H2. The ported {@code TextMod} functions and golden.json are NOT touched; the hardening is a separate step in front of them.
 * Only placeholder words are used.
 */
class TextPrepTest {

    private final UUID alice = UUID.randomUUID();

    /** Format and filler characters that were not in the ported removal list. */
    private static final String[] HIDDEN = {"\u061C", "\u2062", "\u2063", "\u2064", "\uFE0F", "\u180E", "\u3164", "\u115F", "\u1160", "\u034F", "\u206A",
            new String(Character.toChars(0xE0041)), new String(Character.toChars(0xE0100))};

    private static boolean ported(String text) {
        TextMod.Result<String> p = TextMod.prepareText(text);
        return p.ok() && TextMod.normalizeForMatch(p.value()).tokens().contains(WORD_1);
    }

    // ───────────── H2 ─────────────

    @Test
    void thePortedFunctionAloneLosesAWordSplitByAHiddenCharacterWhichIsWhyTheStepExists() {
        int missed = 0;
        for (String h : HIDDEN) {
            String split = "alpha" + h + "word";
            if (!ported(split)) missed++;
        }
        assertThat(missed).as("at least one hidden character still splits a word in the ported function").isGreaterThan(0);
    }

    @Test
    void everyHiddenCharacterIsRemovedBeforeTheWordListReadsTheText() {
        for (String h : HIDDEN) {
            String split = "some words alpha" + h + "word more words";
            TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(split);
            assertThat(p.ok()).isTrue();
            assertThat(TextMod.normalizeForMatch(p.value().text()).tokens()).as("U+%04X", h.codePointAt(0)).contains(WORD_1);
        }
    }

    @Test
    void aHiddenCharacterNowDoesNotDodgeTheWordListInTheService() {
        TextModRig r = new TextModRig();
        r.configStore.all("lexicon_only", 100);
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        r.settle();
        for (String h : HIDDEN) {
            TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, ENGLISH + " alpha" + h + "word"), false);
            assertThat(res.worst()).as("U+%04X", h.codePointAt(0)).isNotNull();
            assertThat(res.worst().action()).as("U+%04X", h.codePointAt(0)).isEqualTo("hold");
        }
    }

    @Test
    void aTermTypedWithAHiddenCharacterIsFoldedTheSameWay() {
        TextModRig r = new TextModRig();
        r.configStore.all("lexicon_only", 100);
        r.lexiconStore.live("alpha\u061Cword", "any", "harassment", 3, "word");
        r.settle();
        assertThat(r.service.evaluate(r.comment(alice, ENGLISH + " " + WORD_1), false).worst().action()).isEqualTo("hold");
    }

    @Test
    void ordinaryTextIsUntouchedByTheStep() {
        String s = "Hello, \u0628\u06D5\u06CC\u0627\u0646\u06CC \u0628\u0627\u0634 \u0645\u0631\u062D\u0628\u0627 world!";
        assertThat(TextPrep.preClean(s)).isEqualTo(s);
        assertThat(TextPrep.preClean(null)).isNull();
        assertThat(TextPrep.preClean("a\u2062b")).isEqualTo("ab");
    }

    // ───────────── H1 ─────────────

    private static String filler(int n) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < n) sb.append("ordinary words that people write every day. ");
        return sb.substring(0, n);
    }

    @Test
    void aTextOverTheLimitIsReadInWindowsAndAWordAtTheSeamStillCounts() {
        String text = filler(4997) + " " + WORD_1 + " " + filler(5000);            // the word crosses the end of the first window (5000)
        TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(text);
        assertThat(p.ok()).isTrue();
        assertThat(p.value().windowed()).isTrue();
        assertThat(p.value().windows().size()).isGreaterThan(1);
        boolean whole = p.value().windows().stream().anyMatch(w -> TextMod.normalizeForMatch(w).tokens().contains(WORD_1));
        assertThat(whole).as("one window holds the whole word").isTrue();
    }

    @Test
    void aWriteOverTheLimitStillRunsTheWordListEverywhereAndTheModelOnTheFirstPiecesOnly() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "harassment", 3, "word");
        r.settle();
        String text = filler(12_000) + " " + WORD_1;                                 // the word is past 6000
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, text), false);
        assertThat(res.worst()).as("not skipped because of the length").isNotNull();
        assertThat(res.worst().action()).isEqualTo("hold");
        assertThat(r.model.classifyCalls).isEqualTo(1);
        assertThat(r.model.lastPieces).as("the model reads the first window only").isLessThanOrEqualTo(6);
        assertThat(r.reviews.items.values().iterator().next().text()).as("the review copy is the window with the hit").contains(WORD_1).hasSizeLessThanOrEqualTo(6000);
    }

    @Test
    void aWriteOverTheLimitIsStillFailOpenForTheModelAndStillEscalatesChildSafety() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.lexiconStore.live(WORD_1, "any", "minor_sexual", 3, "word");
        r.settle();
        r.model.throwOnClassify = true;
        TextModerationService.SubmissionResult res = r.service.evaluate(r.chat(alice, filler(9000) + " " + WORD_1), false);
        assertThat(res.worst()).isNotNull();
        assertThat(res.worst().action()).isEqualTo("escalate");
    }

    @Test
    void aCleanVeryLongTextIsAllowedAndTheWorkIsCapped() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.settle();
        TextModerationService.SubmissionResult res = r.service.evaluate(r.comment(alice, filler(400_000)), false);
        assertThat(res.worst().action()).isEqualTo("allow");
        TextMod.Result<TextPrep.Prepared> p = TextPrep.prepare(filler(400_000));
        assertThat(p.value().windows().size()).isLessThanOrEqualTo(TextPrep.MAX_WINDOWS);
    }

    @Test
    void theAdvisoryCheckStillRefusesAnOverlongText() {
        TextModRig r = new TextModRig();
        r.configStore.all("enforce", 100);
        r.settle();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> r.service.check(alice, "comment", filler(7000), null))
                .isInstanceOfSatisfying(TextModerationService.InvalidText.class, e -> assertThat(e.reason()).isEqualTo("too_long"));
    }

    @Test
    void emptyAndNonTextAreStillRefused() {
        assertThat(TextPrep.prepare("   ").ok()).isFalse();
        assertThat(TextPrep.prepare("\u2062\u061C").ok()).as("only hidden characters is empty").isFalse();
        assertThat(TextPrep.prepare(42).ok()).isFalse();
        assertThat(TextPrep.prepare(List.of()).code()).isEqualTo("not_text");
    }
}
