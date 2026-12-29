package ak.dev.nibras.app.feed.core;

import ak.dev.nibras.app.feed.ranking.QualityRisk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class TextAndCursorTest {

    @Test @DisplayName("#17 per-block language and direction: Sorani and Arabic are RTL, Kurmanji and English LTR")
    void languages() {
        assertThat(LanguageDetector.detect("ئەمە پۆستێکی تاقیکردنەوەیە و ڕێز و ڵێو").language()).isEqualTo("ckb");
        assertThat(LanguageDetector.detect("ئەمە پۆستێکی تاقیکردنەوەیە").direction()).isEqualTo("rtl");
        assertThat(LanguageDetector.detect("هذا منشور تجريبي عن التفسير والحديث").language()).isEqualTo("ar");
        assertThat(LanguageDetector.detect("هذا منشور تجريبي").direction()).isEqualTo("rtl");
        assertThat(LanguageDetector.detect("Ez di vê babetê de bi te re hevdeng im û ew rast e").language()).isEqualTo("kmr");
        assertThat(LanguageDetector.detect("Ez bi te re razî me, ev pir baş e").direction()).isEqualTo("ltr");
        assertThat(LanguageDetector.detect("This changes how I read the second chapter.").language()).isEqualTo("en");
        assertThat(LanguageDetector.detect(null).direction()).isEqualTo("ltr");
        // a Kurmanji comment under a Sorani post is LTR inside an RTL layout — decided per block
        assertThat(LanguageDetector.detect("Ez bi te re razî me").rtl()).isFalse();
        assertThat(LanguageDetector.detect("ئەمە پۆستێکی تاقیکردنەوەیە").rtl()).isTrue();
    }

    @Test @DisplayName("§24 cursors are opaque, round-trip exactly and a bad one means 'first page'")
    void cursors() {
        Instant t = Instant.parse("2026-12-19T10:15:30.123456Z");
        String c = Cursors.encode("c", t);
        assertThat(c).startsWith("c_").doesNotContain(":");
        assertThat(Cursors.decode("c", c)).isEqualTo(t);
        assertThat(Cursors.decode("c", null)).isNull();
        assertThat(Cursors.decode("c", "garbage!!")).isNull();
        assertThat(Cursors.decode("c", "2026-12-19T10:15:30Z")).isEqualTo(Instant.parse("2026-12-19T10:15:30Z"));
    }

    @Test @DisplayName("§12 quality risk flags spam and bait but never an ordinary scholarly discussion")
    void quality() {
        assertThat(QualityRisk.estimate("This changes how I read the second chapter, see the footnote on isnad.")).isZero();
        assertThat(QualityRisk.estimate("FREE FOLLOWERS http://a.example http://b.example http://c.example http://d.example")).isGreaterThan(0.5);
        assertThat(QualityRisk.estimate("like and share if you agree!!!!!!")).isGreaterThan(0.2);
        assertThat(QualityRisk.estimate("buy buy buy buy buy buy buy buy buy buy")).isGreaterThan(0.2);
        assertThat(QualityRisk.estimate("The Hanafi and Shafi'i schools differ on this point; the evidence is discussed below.")).isZero();
        assertThat(QualityRisk.estimate(null)).isZero();
    }

    @Test @DisplayName("§3.1 tiers: weights, eligibility flag and derivation")
    void tiers() {
        var p = new ak.dev.nibras.app.feed.config.FeedProperties().getSocial();
        assertThat(RelationshipTier.CLOSE_FRIEND.weight(p)).isEqualTo(1.2);
        assertThat(RelationshipTier.MUTUAL.weight(p)).isEqualTo(1.0);
        assertThat(RelationshipTier.FOLLOWING.weight(p)).isEqualTo(0.8);
        assertThat(RelationshipTier.FOLLOWER.weight(p)).isEqualTo(0.4);
        assertThat(RelationshipTier.NONE.weight(p)).isZero();
        assertThat(RelationshipTier.of(true, true, false)).isEqualTo(RelationshipTier.MUTUAL);
        assertThat(RelationshipTier.of(true, false, false)).isEqualTo(RelationshipTier.FOLLOWING);
        assertThat(RelationshipTier.of(false, true, false)).isEqualTo(RelationshipTier.FOLLOWER);
        assertThat(RelationshipTier.of(false, false, true)).isEqualTo(RelationshipTier.NONE);   // a close-friends entry alone is not a relationship
        assertThat(RelationshipTier.of(true, false, true)).isEqualTo(RelationshipTier.CLOSE_FRIEND);
        // §3.2: a mutual friend with history is stronger than a one-way follow with none
        double mutual = FeedMath.relStrength(p, true, 6, 4, 0, 0.4, 0.3);
        double oneWay = FeedMath.relStrength(p, false, 0, 0, 0, 0, 0);
        assertThat(mutual).isGreaterThan(oneWay);
        assertThat(oneWay).isGreaterThanOrEqualTo(p.getThetaRel());     // a plain follow clears the relevance floor (acceptance #1)
        assertThat(mutual).isBetween(0.0, 1.0);
    }
}
