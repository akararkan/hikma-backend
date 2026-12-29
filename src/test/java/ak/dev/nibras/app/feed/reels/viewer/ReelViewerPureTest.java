package ak.dev.nibras.app.feed.reels.viewer;

import ak.dev.nibras.app.feed.reels.ReelDtos.ReelEvent;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.FollowState;
import ak.dev.nibras.app.feed.reels.viewer.ReelViewerDtos.ViewerEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Pure rules of the Reels viewer: name safety, look-alikes, follow state, mentions, aspect, events (spec §3, §9.3, §11). */
class ReelViewerPureTest {

    // ── display names (§3.2, edge cases #1–#5) ───────────────────────────

    @Test
    void hiddenDirectionControlsAreRemovedButZwnjIsKept() {
        String raw = "Sa‮ra⁦h⁩ ‏x";
        assertThat(DisplayNames.sanitize(raw, 50, true)).isEqualTo("Sarah x");
        String sorani = "کوردی‌یە";                      // ZWNJ is part of the spelling
        assertThat(DisplayNames.sanitize(sorani, 50, true)).isEqualTo(sorani);
    }

    @Test
    void zeroWidthTricksAndControlCharactersAreRemovedAndSpacesCollapsed() {
        assertThat(DisplayNames.sanitize("  Omar​‍  \t Ali\u0007 ", 50, true)).isEqualTo("Omar Ali");
    }

    @Test
    void invisibleOnlyNamesBecomeNull() {
        assertThat(DisplayNames.sanitize("​‮⁦ ‌", 50, true)).isNull();
        assertThat(DisplayNames.sanitize("   ", 50, true)).isNull();
    }

    @Test
    void lengthIsCountedInGraphemesSoKurdishLettersAndEmojiAreNeverCut() {
        String family = "👨‍👩‍👧‍👦";                               // one grapheme, seven code points
        assertThat(DisplayNames.graphemeCount(family)).isEqualTo(1);
        assertThat(DisplayNames.graphemeCount("ڕێگە")).isEqualTo(4);
        String name = "ڕێگە" + family + "abc";
        String cut = DisplayNames.sanitize(name, 5, true);
        assertThat(cut).isEqualTo("ڕێگە" + family);                // the emoji survives whole, never half
        assertThat(DisplayNames.truncateGraphemes("ééé", 2)).isEqualTo("éé");
    }

    @Test
    void aTrailingFakeBadgeIsStrippedAndDetected() {
        assertThat(DisplayNames.sanitize("Sara ✔", 50, true)).isEqualTo("Sara");
        assertThat(DisplayNames.sanitize("Sara ✅", 50, true)).isEqualTo("Sara");
        assertThat(DisplayNames.sanitize("Sara ☑️", 50, true)).isEqualTo("Sara");
        assertThat(DisplayNames.sanitize("Sara 🔵", 50, true)).isEqualTo("Sara");
        assertThat(DisplayNames.endsWithFakeBadge("Omar ✓")).isTrue();
        assertThat(DisplayNames.endsWithFakeBadge("Omar 🌙")).isFalse();
        assertThat(DisplayNames.sanitize("✔ Sara", 50, true)).isEqualTo("✔ Sara");   // only a trailing mark looks like a badge
    }

    @Test
    void arabicKurdishAndMixedNamesSurviveIntact() {
        assertThat(DisplayNames.sanitize("سارا Sara", 50, true)).isEqualTo("سارا Sara");
        assertThat(DisplayNames.sanitize("Hêvî Çiya", 50, true)).isEqualTo("Hêvî Çiya");
    }

    // ── look-alike handles (§3.2 impersonation) ──────────────────────────

    @ParameterizedTest
    @CsvSource({ "sara.k,sara_k", "sara.k,saraK", "omar,0mar", "khalid,kha1id", "mohammed,rnohammed",
                 "wali,vvali", "dalil,claIil", "nibras,nibrаs" })
    void lookAlikesShareASkeleton(String a, String b) {
        assertThat(HandleSkeleton.confusable(a, b)).as(a + " vs " + b).isTrue();
    }

    @Test
    void differentHandlesAndTheSameHandleAreNotLookAlikes() {
        assertThat(HandleSkeleton.confusable("sara", "omar")).isFalse();
        assertThat(HandleSkeleton.confusable("sara", "SARA")).isFalse();     // same handle, case-insensitive
    }

    // ── follow state (§5.4) ──────────────────────────────────────────────

    @Test
    void followStateCoversEveryCase() {
        UUID me = UUID.randomUUID(), a = UUID.randomUUID();
        assertThat(ReelItemEnricher.followState(me, me, Set.of(), Set.of())).isEqualTo(FollowState.SELF);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(a), Set.of(a))).isEqualTo(FollowState.MUTUAL);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(a), Set.of())).isEqualTo(FollowState.FOLLOWING);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(), Set.of(a))).isEqualTo(FollowState.FOLLOWS_YOU);
        assertThat(ReelItemEnricher.followState(me, a, Set.of(), Set.of())).isEqualTo(FollowState.NONE);
        assertThat(ReelItemEnricher.followState(null, a, Set.of(), Set.of())).isEqualTo(FollowState.NONE);
    }

    @Test
    void commentPermissionFollowsTheCreatorsSetting() {
        UUID r = UUID.randomUUID(), a = UUID.randomUUID();
        ReelMetaStore.Meta everyone = ReelMetaStore.Meta.defaults(r, a);
        ReelMetaStore.Meta followers = new ReelMetaStore.Meta(r, a, null, null, null, null, false, "FOLLOWERS", true, false, List.of(), null, null, null);
        ReelMetaStore.Meta off = new ReelMetaStore.Meta(r, a, null, null, null, null, false, "OFF", true, false, List.of(), null, null, null);
        assertThat(ReelItemEnricher.commentsAllowed(everyone, false, false)).isTrue();
        assertThat(ReelItemEnricher.commentsAllowed(followers, false, false)).isFalse();
        assertThat(ReelItemEnricher.commentsAllowed(followers, false, true)).isTrue();
        assertThat(ReelItemEnricher.commentsAllowed(followers, true, false)).isTrue();
        assertThat(ReelItemEnricher.commentsAllowed(off, true, true)).isFalse();
    }

    // ── caption mentions and media aspect ────────────────────────────────

    @Test
    void mentionsAreParsedWithoutEmailAddressesOrTrailingDots() {
        assertThat(ReelItemEnricher.mentions("hi @sara.k and @omar_ali. mail a@b.com @x @sara.k"))
                .containsExactly("sara.k", "omar_ali");
        assertThat(ReelItemEnricher.mentions("سڵاو @hevi.k")).containsExactly("hevi.k");
        assertThat(ReelItemEnricher.mentions(null)).isEmpty();
    }

    @Test
    void aspectIsNamedForCommonShapes() {
        assertThat(ReelItemEnricher.aspect(1080, 1920)).isEqualTo("9:16");
        assertThat(ReelItemEnricher.aspect(1920, 1080)).isEqualTo("16:9");
        assertThat(ReelItemEnricher.aspect(1080, 1080)).isEqualTo("1:1");
        assertThat(ReelItemEnricher.aspect(1080, 1350)).isEqualTo("4:5");
        assertThat(ReelItemEnricher.aspect(null, null)).isEqualTo("9:16");
    }

    // ── restricted words (creator tool) ──────────────────────────────────

    @Test
    void restrictedWordsMatchWholeWordsAcrossKeyboardVariants() {
        assertThat(ReelViewerService.restricted("this is SPAM here", List.of("spam"))).isTrue();
        assertThat(ReelViewerService.restricted("spammer", List.of("spam"))).isFalse();
        assertThat(ReelViewerService.restricted("buy cheap pills now", List.of("cheap pills"))).isTrue();
        assertThat(ReelViewerService.restricted("کتێبی باش", List.of("كتيبی"))).isTrue();          // Arabic keyboard variant
        assertThat(ReelViewerService.restricted("anything", List.of())).isFalse();
    }

    // ── events (§9.3) ───────────────────────────────────────────────────

    @Test
    void learningEventsMapOntoTheEngineAndUiEventsDoNot() {
        UUID r = UUID.randomUUID();
        ReelEvent like = ReelViewerEvents.toEngine(new ViewerEvent("e1", "like", r, "s", Instant.now(), null, null, null, null, null, 0));
        assertThat(like.type()).isEqualTo("reel_interaction");
        assertThat(like.interaction()).isEqualTo("like");
        ReelEvent end = ReelViewerEvents.toEngine(new ViewerEvent("e2", "view_end", r, "s", Instant.now(), 9000, 21000, 0, null, null, 0));
        assertThat(end.type()).isEqualTo("reel_view_end");
        assertThat(end.watchMs()).isEqualTo(9000);
        assertThat(ReelViewerEvents.toEngine(new ViewerEvent("e3", "view_50_percent", r, "s", null, null, null, null, null, null, 0)).mark()).isEqualTo(50);
        assertThat(ReelViewerEvents.toEngine(new ViewerEvent("e4", "not_interested", r, "s", null, null, null, null, null, null, 0)).feedback()).isEqualTo("not_interested");
        for (String ui : ReelViewerEvents.UI_ONLY) {
            assertThat(ReelViewerEvents.toEngine(new ViewerEvent("u", ui, r, "s", null, null, null, null, null, null, 0))).as(ui).isNull();
        }
        assertThat(ReelViewerEvents.toEngine(new ViewerEvent("x", "made_up", r, "s", null, null, null, null, null, null, 0))).isNull();
    }

    @Test
    void everySpecEventNameIsAccepted() {
        for (String t : List.of("impression", "view_start", "view_3s", "view_50_percent", "completion", "replay", "pause",
                "mute_toggle", "like", "unlike", "comment_open", "comment_post", "share_open", "share_target", "save",
                "unsave", "follow", "profile_open", "sound_open", "tag_open", "not_interested", "report_open",
                "report_submit", "scrub", "speed_change", "quality_change", "error")) {
            assertThat(ReelViewerEvents.TYPES).as(t).contains(t);
        }
    }

    // ── share page escaping ──────────────────────────────────────────────

    @Test
    void sharePageEscapesEverythingAndDropsDirectionControls() {
        assertThat(ReelSharePageController.esc("<script>\"x\"&'y'‮")).isEqualTo("&lt;script&gt;&quot;x&quot;&amp;&#39;y&#39;");
    }
}
