package ak.dev.nibras.app.signup.rules;

import ak.dev.nibras.app.signup.rules.SignupRules.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.DoubleSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Own tests next to the golden ones: properties and edges the golden file does not pin down. */
class SignupRulesTest {

    @Test
    void everyCandidateValidates() {
        String[][] people = {{"Aso", "Karim"}, {"ئاسۆ", "کەریم"}, {"😀", null}, {"Ali", null}, {"Şêrko", "Ahmed Jean-Luc"}, {"x", "y"}, {"Ünal", "Çelik"},
                {"محمد", "الحسين"}, {"a".repeat(40), "b".repeat(40)}, {"Admin", null}, {"Nibras", null}, {"1234567", "89"}};
        for (String[] p : people) {
            for (int seed = 0; seed < 25; seed++) {
                List<String> out = SignupRules.usernameCandidates(p[0], p[1], SignupRules.seededRandom(seed), 20);
                assertThat(out).as(p[0] + " seed " + seed).isNotEmpty().doesNotHaveDuplicates();
                for (String c : out) assertThat(SignupRules.validateUsername(c).ok()).as(c).isTrue();
            }
        }
    }

    @Test
    void seededRandomIsRepeatableAndInRange() {
        DoubleSupplier a = SignupRules.seededRandom(42), b = SignupRules.seededRandom(42), c = SignupRules.seededRandom(43);
        boolean differs = false;
        for (int i = 0; i < 1000; i++) {
            double x = a.getAsDouble(), y = b.getAsDouble(), z = c.getAsDouble();
            assertThat(x).isEqualTo(y).isGreaterThanOrEqualTo(0).isLessThan(1);
            differs |= x != z;
        }
        assertThat(differs).isTrue();
        // seeds above 2^31 keep their low 32 bits like "seed >>> 0"
        assertThat(SignupRules.seededRandom(0xFFFFFFFFL).getAsDouble()).isEqualTo(SignupRules.seededRandom(-1).getAsDouble());
    }

    @Test
    void ageGateBoundaries() {
        assertThat(SignupRules.checkBirthDate("2013-12-29", "2026-12-29").value().age()).isEqualTo(13);
        assertThat(SignupRules.checkBirthDate("2013-12-30", "2026-12-29").code()).isEqualTo("too_young");
        assertThat(SignupRules.checkBirthDate("2008-12-29", "2026-12-29").value().ageGroup()).isEqualTo(AgeGroup.ADULT);
        assertThat(SignupRules.checkBirthDate("2008-12-30", "2026-12-29").value().ageGroup()).isEqualTo(AgeGroup.MINOR);
        assertThat(SignupRules.checkBirthDate("1906-12-29", "2026-12-29").value().age()).isEqualTo(120);
        assertThat(SignupRules.checkBirthDate("1905-12-30", "2026-12-29").value().age()).isEqualTo(120);
        assertThat(SignupRules.checkBirthDate("1905-12-29", "2026-12-29").code()).isEqualTo("too_old");
        assertThat(SignupRules.checkBirthDate("2013-12-30", "2026-12-29", 12).ok()).isTrue();
        assertThat(SignupRules.checkBirthDate("2000-1-1", "2026-12-29").code()).isEqualTo("invalid_date");
        assertThat(SignupRules.checkBirthDate("0000-01-01", "2026-12-29").code()).isEqualTo("invalid_date");
        assertThat(SignupRules.checkBirthDate("2000-01-01\n", "2026-12-29").code()).isEqualTo("invalid_date");
    }

    @Test
    void resendDelayGrowsWithSends() {
        long[] expected = {30_000, 60_000, 120_000, 300_000, 300_000};
        for (int sends = 1; sends <= 5; sends++) {
            OtpContext just = new OtpContext(1_000_000, 0, 0, 0, 0, 1_000_000L, sends, 0, null, true, 100);
            OtpDecision d = SignupRules.decideOtpSend(just);
            assertThat(d.allow()).isFalse();
            assertThat(d.why()).isEqualTo(OtpWhy.TOO_SOON);
            assertThat(d.retryAfterMs()).isEqualTo(expected[sends - 1]);
            OtpContext later = new OtpContext(1_000_000 + expected[sends - 1], 0, 0, 0, 0, 1_000_000L, sends, 0, null, true, 100);
            assertThat(SignupRules.decideOtpSend(later).allow()).isTrue();
        }
    }

    @Test
    void reservedWordsAndDisguises() {
        for (String s : new String[]{"admin", "Admin", "@admin", "a.d.m.i.n", "adm1n", "adrnin", "n1bras", "NIBRAS", "support_", "r"}) {
            if (s.endsWith("_")) continue;      // bad_edge comes first
            assertThat(SignupRules.validateUsername(s).code()).as(s).isIn("reserved", "too_short");
        }
        assertThat(SignupRules.validateUsername("nibras_fan").ok()).isTrue();    // only the exact brand handles are reserved
        assertThat(SignupRules.validateUsername("signin").code()).isEqualTo("reserved");
        assertThat(SignupRules.validateUsername("follow-requests").code()).isEqualTo("bad_char");
    }

    @Test
    void namesBlockedWordsAndScripts() {
        NameOptions blocked = new NameOptions(Set.of("badword"), false);
        assertThat(SignupRules.validateNames("BadWord", null, blocked).code()).isEqualTo("first:blocked_word");
        assertThat(SignupRules.validateNames("Ali", "Bad Word", blocked).ok()).isTrue();                          // only a whole word in search-key form is blocked
        assertThat(SignupRules.validateNames("Ali", "Ali Bad\u00ADword", blocked).code()).isEqualTo("last:blocked_word");   // invisible characters do not hide it
        assertThat(SignupRules.validateNames("Ali", "Baaaa").code()).isEqualTo("last:repeated");
        assertThat(SignupRules.validateNames("Ali", "Baaa").ok()).isTrue();
        assertThat(SignupRules.validateNames("A\u0430", null).code()).isEqualTo("first:mixed_script");       // Cyrillic a inside Latin
        assertThat(SignupRules.validateNames("Ali", "Ali Мария").ok()).isTrue();                              // one script per word, not per name
        assertThat(SignupRules.validateNames("-Ali", null).code()).isEqualTo("first:bad_punctuation");
        assertThat(SignupRules.validateNames("A'l-i'x", null).code()).isEqualTo("first:bad_punctuation");     // three punctuation marks
        assertThat(SignupRules.validateNames("\u0645\u062D\u0645\u062F", "\u0639\u0644\u064A").ok()).isTrue();
        assertThat(SignupRules.validateNames("\ud83d\ude00", null).code()).isEqualTo("first:bad_char");
        assertThat(SignupRules.validateNames("Ab".repeat(20), null).ok()).isTrue();
        assertThat(SignupRules.validateNames("\uD801\uDC00\uD801\uDC01".repeat(20), null).ok()).isTrue();                // 40 code points, 80 UTF-16 units (Deseret letters)
        assertThat(SignupRules.validateNames("\uD801\uDC00\uD801\uDC01".repeat(21), null).code()).isEqualTo("first:too_long");
    }

    @Test
    void scriptClassesMatchJavaScriptScriptProperty() {
        assertThat(SignupRules.scriptOf('a')).isEqualTo("LATIN");
        assertThat(SignupRules.scriptOf('\u0645')).isEqualTo("ARABIC");       // م
        assertThat(SignupRules.scriptOf('\u06C6')).isEqualTo("ARABIC");       // ۆ (Kurdish)
        assertThat(SignupRules.scriptOf('\u0430')).isEqualTo("CYRILLIC");
        assertThat(SignupRules.scriptOf('\u03B1')).isEqualTo("GREEK");
        assertThat(SignupRules.scriptOf('\u4E2D')).isEqualTo("HAN");
        assertThat(SignupRules.scriptOf('\u0E01')).isEqualTo("THAI");
        assertThat(SignupRules.scriptOf('\u0B85')).isEqualTo("Other");        // Tamil
        assertThat(SignupRules.scriptOf('\u00AA')).isEqualTo("LATIN");        // feminine ordinal: Script=Latin like in JS
    }

    @Test
    void normalizeNameHandlesInvisibleCharacters() {
        assertThat(SignupRules.normalizeName("  Aso \t\n Karim  ")).isEqualTo("Aso Karim");
        assertThat(SignupRules.normalizeName("A\u200Bs\u00ADo")).isEqualTo("Aso");
        assertThat(SignupRules.normalizeName("\u200C\u200Cab\u200C\u200C\u200Ccd\u200C")).isEqualTo("ab\u200Ccd");
        assertThat(SignupRules.normalizeName("   ")).isEmpty();
        assertThat(SignupRules.normalizeName("e\u0301")).isEqualTo("\u00E9");   // NFC
    }

    @Test
    void passwordEdges() {
        assertThat(SignupRules.validatePassword("12345678").ok()).isTrue();      // no forced symbols; only the context list makes it "common"
        assertThat(SignupRules.validatePassword("aaaaaaaa").code()).isEqualTo("repeated");
        assertThat(SignupRules.validatePassword("a".repeat(129)).code()).isEqualTo("too_long");
        assertThat(SignupRules.validatePassword("a".repeat(127) + "b").ok()).isTrue();
        assertThat(SignupRules.validatePassword("correct horse battery").ok()).isTrue();
        PasswordContext ctx = new PasswordContext("aso", null, List.of("Karim"), null);
        assertThat(SignupRules.validatePassword("xxKARIMxx", ctx).code()).isEqualTo("contains_identity");
        assertThat(SignupRules.validatePassword("asoasoaso1", ctx).ok()).isTrue();       // "aso" is shorter than 4 characters: not checked
    }

    @Test
    void flowNeverSkipsRequiredOrReentersIdentity() {
        FlowState st = SignupRules.START;
        for (StepId id : SignupRules.stepIds("phone", "otp", "name", "birthday", "username", "secure")) st = SignupRules.completeStep(st, id).value();
        assertThat(SignupRules.completeStep(st, StepId.NAME).code()).isEqualTo("not_allowed");
        assertThat(SignupRules.completeStep(SignupRules.START, StepId.SECURE).code()).isEqualTo("not_allowed");
        Progress pr = SignupRules.progress(st);
        assertThat(pr.done()).isEqualTo(6);
        assertThat(pr.total()).isEqualTo(11);
        assertThat(pr.percent()).isEqualTo(55);
        st = SignupRules.skipStep(st, StepId.INTERESTS).value();
        assertThat(SignupRules.nextStep(st)).isEqualTo("avatar");
        assertThat(SignupRules.skipStep(st, null).code()).isEqualTo("unknown_step");
    }

    @Test
    void interestsDeduplicate() {
        Set<String> catalog = Set.of("a", "b", "c", "d");
        var r = SignupRules.validateInterests(List.of("a", "b", "a", "c"), List.of("d", "d"), catalog);
        assertThat(r.ok()).isTrue();
        assertThat(r.value().selected()).containsExactly("a", "b", "c");
        assertThat(r.value().lessOf()).containsExactly("d");
        assertThat(SignupRules.validateInterests(List.of("a", "b"), List.of(), catalog).code()).isEqualTo("too_few");
    }

    @Test
    void pickAvailableSkipsTaken() {
        assertThat(SignupRules.pickAvailable(List.of("a", "b", "c", "d"), Set.of("b"), 2)).containsExactly("a", "c");
        assertThat(SignupRules.pickAvailable(List.of("a", "b"), Set.of())).containsExactly("a", "b");
    }
}
