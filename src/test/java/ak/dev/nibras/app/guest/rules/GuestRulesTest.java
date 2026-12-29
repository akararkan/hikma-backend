package ak.dev.nibras.app.guest.rules;

import ak.dev.nibras.app.guest.rules.GuestRules.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Cases that golden.json does not list but the server relies on: the open-redirect list from the brief and the edges of the JavaScript helpers. */
class GuestRulesTest {

    @Test
    void routeAcceptsOnlyKnownRoutesRebuiltFromValidatedParts() {
        for (String bad : List.of("//host", "//host/reels", "/\\host", "/reels\\x", "http://x", "https://x/reels", "javascript:alert(1)", "/reels/%2e%2e", "/reels/%2E%2E",
                "/reels/%2F", "/reels/%5C", "/reels/%00", "/reels/\u0001", "/reels/\u00e9", "/reels/a b", "/reels/a%", "/reels/a%2", "/reels/a%zz", "/reels//x", "/reels/",
                "/a/b/c/d/e", "/", "", "//reels", "///reels", "x/reels", "http:/reels", "evil.example/reels", "/reels/%C3", "/reels/%ED%A0%80", "/u/%41dmin", "/reels\n", "/reels\r\nX: y", "/tags/%E2%80%8B", " /reels", "/reels ")) {
            assertThat(GuestRules.parseRoute(bad)).as("route " + bad.replace("\n", "\\n")).isNull();
            assertThat(GuestRules.sanitizeReturnTo(bad)).as("sanitized " + bad.replace("\n", "\\n")).isEqualTo("/reels");
        }
        assertThat(GuestRules.parseRoute("/reels?focus=comment#frag").path()).isEqualTo("/reels?focus=comment");
        assertThat(GuestRules.parseRoute("/reels?focus=nope").path()).isEqualTo("/reels");
        assertThat(GuestRules.parseRoute("/reels?focus=nope&focus=buy").focus()).isEqualTo("buy");
        assertThat(GuestRules.parseRoute("/reels?focus=buy&focus=nope").focus()).isEqualTo("buy");
        assertThat(GuestRules.parseRoute("/u/aso.karim?focus=").focus()).isNull();
        assertThat(GuestRules.parseRoute("/p/a%2Db").path()).isEqualTo("/p/a-b");
    }

    @Test
    void routeLengthLimit() {
        String ok = "/p/" + "a".repeat(64);
        assertThat(GuestRules.parseRoute(ok)).isNotNull();
        assertThat(GuestRules.parseRoute("/p/" + "a".repeat(65))).isNull();
        assertThat(GuestRules.parseRoute("/reels?" + "x".repeat(300))).isNull();
    }

    @Test
    void usernameShape() {
        for (String ok : List.of("aso.karim", "abc", "a_b", "a1b", "a".repeat(30))) assertThat(GuestRules.isGuestUsername(ok)).as(ok).isTrue();
        for (String bad : List.of("ab", "ADMIN", "a..b", ".abc", "abc.", "_abc", "abc_", "a".repeat(31), "a b", "\u0639\u0628\u062f", "abc\n", "", "Abc")) {
            assertThat(GuestRules.isGuestUsername(bad)).as(bad).isFalse();
        }
        assertThat(GuestRules.isGuestUsername(null)).isFalse();
    }

    @Test
    void unknownAndInheritedActionNamesAreRefused() {
        for (String a : List.of("toString", "constructor", "__proto__", "hasOwnProperty", "LIKE", " like", "like ", "")) {
            assertThat(GuestRules.decideAction(GuestRules.MEMBER, a, null).code()).as(a).isEqualTo("unknown_action");
        }
        assertThat(GuestRules.decideAction(GuestRules.GUEST, null, null).code()).isEqualTo("unknown_action");
    }

    @Test
    void targetIdMustBeSafe() {
        assertThat(GuestRules.decideAction(GuestRules.GUEST, "like", new Target("reel", "../x")).code()).isEqualTo("bad_target");
        assertThat(GuestRules.decideAction(GuestRules.GUEST, "like", new Target("reel", "a".repeat(65))).code()).isEqualTo("bad_target");
        assertThat(GuestRules.decideAction(GuestRules.GUEST, "like", new Target("reel", "a".repeat(64))).kind()).isEqualTo("gate");
        assertThat(GuestRules.decideAction(GuestRules.GUEST, "like", new Target("reel", null)).code()).isEqualTo("bad_target");
    }

    @Test
    void nothingIsPerformedExceptTheFourReversibleActions() {
        for (Map.Entry<String, ActionRule> e : GuestRules.GATED_ACTIONS.entrySet()) {
            boolean performed = e.getValue().replay() == Replay.PERFORM;
            assertThat(performed).as(e.getKey()).isEqualTo(List.of("like", "comment_like", "follow", "save").contains(e.getKey()));
        }
    }

    @Test
    void cleanedTextAndLimits() {
        assertThat(GuestRules.clean("  a\u202Eb\u200Bc\u0000d\n\te  ")).isEqualTo("a b c d e");
        assertThat(GuestRules.clean("\u00a0x\u00a0")).isEqualTo("x");
        String emoji = "\uD83D\uDE00".repeat(100);
        assertThat(GuestRules.toPublicProfile(row("displayName", emoji)).value().displayName().codePointCount(0, GuestRules.toPublicProfile(row("displayName", emoji)).value().displayName().length())).isEqualTo(80);
        assertThat(GuestRules.toPublicProfile(row("bio", "b".repeat(400))).value().bio()).hasSize(300);
        assertThat(GuestRules.toPublicProfile(row("avatarUrl", "https://x.test/a b")).value().avatarUrl()).isNull();
        assertThat(GuestRules.toPublicProfile(row("avatarUrl", "https://" + "a".repeat(493))).value().avatarUrl()).isNull();
        assertThat(GuestRules.toPublicProfile(row("avatarUrl", "https://" + "a".repeat(492))).value().avatarUrl()).hasSize(500);
    }

    @Test
    void aMissingOrWronglyTypedOwnerFieldMeansNotPublic() {
        for (String k : List.of("suspended", "deleted", "isPrivate", "guestVisible", "ageGroup", "flagged")) {
            Map<String, Object> r = row("x", "y");
            r.remove(k);
            assertThat(GuestRules.toPublicProfile(r).code()).as("missing " + k).isEqualTo("not_public");
            r.put(k, "false");
            assertThat(GuestRules.toPublicProfile(r).code()).as("string " + k).isEqualTo("not_public");
        }
        Map<String, Object> r = row("x", "y");
        r.remove("searchIndexable");
        assertThat(GuestRules.toPublicProfile(r).ok()).as("searchIndexable does not matter for a profile page").isTrue();
    }

    @Test
    void theIpLimitAlwaysApplies() {
        List<Long> ip = List.of();
        int allowed = 0;
        // every request brings a brand new guest id (an empty device history): the stricter no-device IP limit still stops it
        for (int i = 0; i < 100; i++) {
            BudgetDecision d = GuestRules.decideGuestBudget(BudgetKind.PAGE, ip, null, 1_000_000L + i);
            ip = d.ipStamps();
            if (d.allowed()) allowed++;
        }
        assertThat(allowed).isEqualTo(40);
    }

    @Test
    void aRefusedRequestIsNotRecorded() {
        List<Long> stamps = List.of(1000L, 1001L, 1002L);
        Window w = GuestRules.slidingWindow(stamps, 1500, 3, 1000);
        assertThat(w.allowed()).isFalse();
        assertThat(w.stamps()).isEqualTo(stamps);
        assertThat(w.retryAfterMs()).isEqualTo(500);
    }

    @Test
    void guestIdFromRandomBytesIsValid() {
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        assertThat(GuestRules.isValidGuestId(GuestRules.generateGuestId(b).value())).isTrue();
    }

    @Test
    void jsHelpers() {
        assertThat(GuestRules.encodeUriComponent("a b/\u0646!~*'()")).isEqualTo("a%20b%2F%D9%86!~*'()");
        assertThat(GuestRules.decodeUriComponent("a%20b%2F%D9%86")).isEqualTo("a b/\u0646");
        assertThat(GuestRules.decodeUriComponent("%E0%A4%A")).isNull();
        assertThat(GuestRules.decodeUriComponent("%")).isNull();
        assertThat(GuestRules.jsTrim("\uFEFF\u00a0 x \u3000")).isEqualTo("x");
    }

    private static Map<String, Object> row(String key, Object value) {
        Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("id", "u1");
        r.put("username", "aso.karim");
        r.put("suspended", false);
        r.put("deleted", false);
        r.put("isPrivate", false);
        r.put("guestVisible", true);
        r.put("ageGroup", "adult");
        r.put("flagged", false);
        r.put("searchIndexable", true);
        r.put(key, value);
        return r;
    }
}
