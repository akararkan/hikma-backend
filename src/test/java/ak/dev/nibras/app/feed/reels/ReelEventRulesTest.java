package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.config.FeedProperties;
import ak.dev.nibras.app.feed.core.SessionInterest.Signal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** §14.4 definitions, derived server-side from raw watch time. */
class ReelEventRulesTest {

    private final FeedProperties.Reels cfg = new FeedProperties().getReels();

    @Test @DisplayName("qualified start ≥1s, qualified view ≥2s")
    void qualified() {
        var d = ReelEventRules.derive(1_200, 30_000, 0, false, cfg);
        assertThat(d.qualifiedStart()).isTrue();
        assertThat(d.qualifiedView()).isFalse();
        assertThat(ReelEventRules.derive(2_000, 30_000, 0, false, cfg).qualifiedView()).isTrue();
    }

    @Test @DisplayName("a Reel of 4s or less qualifies at 50% watched")
    void shortReel() {
        assertThat(ReelEventRules.derive(1_900, 3_800, 0, false, cfg).qualifiedView()).isTrue();
        assertThat(ReelEventRules.derive(1_100, 3_800, 0, false, cfg).qualifiedView()).isFalse();
    }

    @Test @DisplayName("fast skip = left before 1.5s, but not inside a scrolling burst")
    void fastSkip() {
        assertThat(ReelEventRules.derive(600, 30_000, 0, false, cfg).fastSkip()).isTrue();
        assertThat(ReelEventRules.derive(600, 30_000, 0, true, cfg).fastSkip()).isFalse();
        assertThat(ReelEventRules.derive(1_600, 30_000, 0, false, cfg).fastSkip()).isFalse();
    }

    @Test @DisplayName("completion = watch ratio ≥ 0.95; the ratio is capped at 1 per loop")
    void completion() {
        var d = ReelEventRules.derive(28_500, 30_000, 0, false, cfg);
        assertThat(d.completed()).isTrue();
        assertThat(d.loops()).isZero();
        assertThat(ReelEventRules.derive(27_000, 30_000, 0, false, cfg).completed()).isFalse();
        assertThat(ReelEventRules.derive(75_000, 30_000, 0, false, cfg).watchRatio()).isEqualTo(1.0);
    }

    @Test @DisplayName("loops are plays after the first full one; a client cannot lower the server's count")
    void loops() {
        assertThat(ReelEventRules.derive(60_000, 30_000, 0, false, cfg).loops()).isEqualTo(1);
        assertThat(ReelEventRules.derive(90_000, 30_000, 0, false, cfg).loops()).isEqualTo(2);
        assertThat(ReelEventRules.derive(10_000, 30_000, 3, false, cfg).loops()).isEqualTo(3);
    }

    @Test @DisplayName("signals: autoplay without attention teaches nothing; completion / replay / skip map correctly")
    void signals() {
        assertThat(ReelEventRules.signalOf(ReelEventRules.derive(1_500, 30_000, 0, true, cfg))).isNull();
        assertThat(ReelEventRules.signalOf(ReelEventRules.derive(28_500, 30_000, 0, false, cfg))).isEqualTo(Signal.COMPLETE);
        assertThat(ReelEventRules.signalOf(ReelEventRules.derive(65_000, 30_000, 0, false, cfg))).isEqualTo(Signal.REPLAY);
        assertThat(ReelEventRules.signalOf(ReelEventRules.derive(400, 30_000, 0, false, cfg))).isEqualTo(Signal.FAST_SKIP);
        assertThat(ReelEventRules.signalOf(ReelEventRules.derive(2_500, 30_000, 0, false, cfg))).isEqualTo(Signal.WATCH_PARTIAL);
    }

    @Test @DisplayName("interaction / feedback mapping; caption and sound toggles teach nothing")
    void mappings() {
        assertThat(ReelEventRules.interactionSignal("share")).isEqualTo(Signal.SHARE);
        assertThat(ReelEventRules.interactionSignal("caption_toggle")).isNull();
        assertThat(ReelEventRules.interactionSignal("sound")).isNull();
        assertThat(ReelEventRules.feedbackSignal("hide")).isEqualTo(Signal.HIDE);
        assertThat(ReelEventRules.feedbackSignal("report")).isNull();
        assertThat(ReelEventRules.strong(Signal.FAST_SKIP)).isFalse();
        assertThat(ReelEventRules.strong(Signal.COMPLETE)).isTrue();
    }
}
