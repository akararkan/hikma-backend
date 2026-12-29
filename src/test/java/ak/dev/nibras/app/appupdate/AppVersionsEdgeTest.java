package ak.dev.nibras.app.appupdate;

import ak.dev.nibras.app.appupdate.AppVersions.PolicyResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The places where Java and JavaScript differ (BRIEF section 12), AC19 (hostile notes) and edge cases that the golden file cannot express. */
class AppVersionsEdgeTest {

    private static Map<String, Object> base() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("platform", "android");
        m.put("latest", "2.0.0");
        m.put("minSupported", "1.0.0");
        m.put("rolloutPercent", 100);
        return m;
    }

    private static PolicyResult parse(Map<String, Object> m) {
        return AppVersions.parsePolicy(m, "android");
    }

    private static List<String> notes(String... lines) {
        Map<String, Object> m = base();
        m.put("notes", Map.of("en", List.of(lines)));
        PolicyResult r = parse(m);
        assertThat(r.ok()).as(String.valueOf(r.code())).isTrue();
        return r.value().notes().getOrDefault("en", List.of());
    }

    // ───────── Java is not JavaScript ─────────

    @Test
    void versionIsMatchedAsAWholeStringNotBeforeALineBreak() {
        assertThat(AppVersions.parseVersion("1.2\n")).as("Java's $ would accept this").isNull();
        assertThat(AppVersions.parseVersion("1.2\r\n")).isNull();
        assertThat(AppVersions.parseVersion("\n1.2")).isNull();
        assertThat(AppVersions.parseVersion("١.٢")).as("Arabic-Indic digits").isNull();
        assertThat(AppVersions.parseVersion("1.2.3.4")).containsExactly(1, 2, 3, 4);
        assertThat(AppVersions.parseVersion("99999.99999.99999.99999")).hasSize(4);
        assertThat(AppVersions.parseVersion("100000")).isNull();
        assertThat(AppVersions.parseVersion(null)).isNull();
        assertThat(AppVersions.parseVersion(2)).as("a number is not a version string").isNull();
    }

    @Test
    void wideSpacesCollapseLikeJavaScriptWhiteSpace() {
        assertThat(notes("a\u00A0\u00A0\u2003b")).containsExactly("a b");
        assertThat(notes("a\u3000\u2009\u202Fb", "\u2003\u00A0x\u00A0\u2003")).containsExactly("a b", "x");
        assertThat(notes("a\u2028b\u2029c")).as("line and paragraph separators").containsExactly("a b c");
        assertThat(notes("a\u0085b")).as("NEL is a control character").containsExactly("a b");
    }

    @Test
    void cutsAt140CodePointsNotUtf16Units() {
        String emoji = "😀".repeat(141);                                     // 282 UTF-16 units, 141 code points
        String cut = notes(emoji).get(0);
        assertThat(cut.codePointCount(0, cut.length())).isEqualTo(140);
        assertThat(cut).isEqualTo("😀".repeat(140));
        assertThat(notes("x".repeat(200)).get(0)).hasSize(140);
        assertThat(notes("y".repeat(140)).get(0)).hasSize(140);
    }

    @Test
    void accentWrittenAsTwoCodePointsBecomesOne() {
        assertThat(notes("e\u0301")).containsExactly("\u00e9");
        String twoPart = "e\u0301".repeat(140);                              // 280 code points before NFC, 140 after: nothing may be cut
        assertThat(notes(twoPart).get(0)).isEqualTo("\u00e9".repeat(140));
    }

    @Test
    void numbersAreReadLikeJavaScript() {
        Map<String, Object> m = base();
        m.put("rolloutPercent", 100.0);
        assertThat(parse(m).ok()).as("100.0 is the integer 100").isTrue();
        m.put("rolloutPercent", 99.5);
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.put("rolloutPercent", "50");
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.put("rolloutPercent", 101);
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.put("rolloutPercent", -1);
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.put("rolloutPercent", true);
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.put("rolloutPercent", null);
        assertThat(parse(m).code()).isEqualTo("rollout");
        m.remove("rolloutPercent");
        assertThat(parse(m).code()).as("rolloutPercent is required").isEqualTo("rollout");
    }

    @Test
    void nextMinTimeMustBeAWholeNumberUpTo2Pow53Minus1() {
        long max = 9_007_199_254_740_991L;
        for (Object after : new Object[]{0, 1_790_000_000_000L, max, (double) max, 12.0}) {
            Map<String, Object> m = base();
            m.put("nextMin", Map.of("version", "1.5", "after", after));
            assertThat(parse(m).ok()).as("after=%s", after).isTrue();
        }
        for (Object after : new Object[]{max + 1, new java.math.BigInteger("99999999999999999999"), 1.5, -1, "5", true, Double.POSITIVE_INFINITY, 1e300}) {
            Map<String, Object> m = base();
            m.put("nextMin", Map.of("version", "1.5", "after", after));
            assertThat(parse(m).code()).as("after=%s", after).isEqualTo("next_min");
        }
        Map<String, Object> m = base();
        m.put("nextMin", Map.of("version", "1.5"));
        assertThat(parse(m).code()).as("no time").isEqualTo("next_min");
        for (Object notAnObject : new Object[]{5, "x", List.of(), true}) {
            m = base();
            m.put("nextMin", notAnObject);
            assertThat(parse(m).code()).as("nextMin=%s", notAnObject).isEqualTo("next_min");
        }
        m = base();
        m.put("nextMin", Map.of("version", "2.0.1", "after", 5));
        assertThat(parse(m).code()).as("above latest").isEqualTo("next_min");
    }

    @Test
    void missingIsNotTheSameAsNull() {
        Map<String, Object> m = base();
        m.put("blocked", null);
        assertThat(parse(m).code()).as("blocked: null is refused (JavaScript: null, not undefined)").isEqualTo("blocked");
        m = base();
        m.put("notes", null);
        assertThat(parse(m).code()).isEqualTo("notes");
        m = base();
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("en", null);
        m.put("notes", n);
        assertThat(parse(m).code()).isEqualTo("notes");
        m = base();
        m.put("recommended", null);
        m.put("nextMin", null);
        m.put("minOs", null);
        PolicyResult ok = parse(m);
        assertThat(ok.ok()).isTrue();
        assertThat(ok.value().recommended()).isNull();
        assertThat(ok.value().nextMin()).isNull();
        assertThat(ok.value().minOs()).isNull();
        assertThat(ok.value().blocked()).isEmpty();
    }

    @Test
    void firstFailingRuleDecidesTheCode() {
        Map<String, Object> m = base();
        m.put("platform", "ios");
        m.put("latest", "x");
        assertThat(parse(m).code()).isEqualTo("platform");
        m.put("platform", "android");
        assertThat(parse(m).code()).isEqualTo("latest");
        m.put("latest", "2.0.0");
        m.put("minSupported", "2.0.1");
        m.put("rolloutPercent", 1000);
        assertThat(parse(m).code()).isEqualTo("min_above_latest");
        assertThat(AppVersions.parsePolicy(null, "android").code()).isEqualTo("shape");
        assertThat(AppVersions.parsePolicy(List.of(), "android").code()).isEqualTo("shape");
        assertThat(AppVersions.parsePolicy("x", "android").code()).isEqualTo("shape");
        Map<String, Object> blocked = base();
        blocked.put("blocked", List.of("2.0.0"));
        assertThat(parse(blocked).code()).as("a blocked version must be OLDER than latest").isEqualTo("blocked_latest");
        List<String> fiftyOne = new ArrayList<>();
        for (int i = 0; i < 51; i++) fiftyOne.add("1.0." + i);
        blocked.put("blocked", fiftyOne);
        assertThat(parse(blocked).code()).isEqualTo("blocked");
        blocked.put("blocked", fiftyOne.subList(0, 50));
        assertThat(parse(blocked).ok()).isTrue();
    }

    @Test
    void theResultIsRebuiltAndNothingElseSurvives() {
        Map<String, Object> m = base();
        m.put("evil", "<script>");
        m.put("requireVersionHeader", "true");
        PolicyResult r = parse(m);
        assertThat(r.ok()).isTrue();
        assertThat(r.value().requireVersionHeader()).as("only the boolean true counts").isFalse();
        assertThat(PolicyJson.toMap(r.value())).doesNotContainKey("evil").hasSize(10);
        m.put("requireVersionHeader", true);
        assertThat(parse(m).value().requireVersionHeader()).isTrue();
    }

    // ───────── AC19: hostile notes ─────────

    @Test
    void hostileNotesBecomePlainCleanedText() {
        assertThat(notes("<b>bold</b> <script>alert(1)</script>")).containsExactly("<b>bold</b> <script>alert(1)</script>");   // stays TEXT: the app shows a text view, never HTML
        assertThat(notes("see https://evil.example/x now")).containsExactly("see https://evil.example/x now");                 // no link is built or removed: it is only text
        assertThat(notes("a\u0000b\u0007c\u001Fd\u007Fe")).containsExactly("a b c d e");
        assertThat(notes("safe\u202Egnp.exe\u202C", "x\u2066y\u2069z")).containsExactly("safe gnp.exe", "x y z");
        assertThat(notes("a\u200Bb\uFEFFc\u200E\u200Fd")).containsExactly("a b c d");
        assertThat(notes("tab\tand\nnewline\r\nhere")).containsExactly("tab and newline here");
        assertThat(notes("   ", "\u0000", "", "ok")).as("empty lines are dropped").containsExactly("ok");
        assertThat(notes("1", "2", "3", "4", "5", "6", "7")).as("at most 5 lines").containsExactly("1", "2", "3", "4", "5");
    }

    @Test
    void noNoteCanBeLongerThan140CodePointsOrContainAControlOrBidiCharacter() {
        StringBuilder all = new StringBuilder();
        for (int cp = 0; cp < 0x3000; cp++) {
            if (cp >= 0xD800 && cp <= 0xDFFF) continue;
            all.appendCodePoint(cp);
        }
        String hostile = all.toString();
        for (int i = 0; i + 100 <= hostile.length(); i += 100) {
            for (String line : notes(hostile.substring(i, i + 100))) {
                assertThat(line.codePointCount(0, line.length())).isLessThanOrEqualTo(140);
                line.codePoints().forEach(cp -> {
                    assertThat(Character.getType(cp)).as("U+%04X", cp).isNotIn((int) Character.CONTROL, (int) Character.LINE_SEPARATOR, (int) Character.PARAGRAPH_SEPARATOR);
                    assertThat(cp).as("bidi / zero width U+%04X", cp).isNotIn(0x200B, 0x200E, 0x200F, 0xFEFF);
                    assertThat(cp >= 0x202A && cp <= 0x202E || cp >= 0x2066 && cp <= 0x2069).as("bidi U+%04X", cp).isFalse();
                });
                assertThat(line).doesNotContain("  ");
            }
        }
    }

    @Test
    void unknownLanguagesAreIgnoredAndOrderFollowsTheOriginal() {
        Map<String, Object> m = base();
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("fr", List.of("bonjour"));
        n.put("en", List.of("hi"));
        n.put("ckb", List.of("x"));
        m.put("notes", n);
        PolicyResult r = parse(m);
        assertThat(r.value().notes().keySet()).containsExactly("ckb", "en");
        n.put("ar", List.of(1));
        assertThat(parse(m).code()).isEqualTo("notes");
    }
}
