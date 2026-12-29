package ak.dev.nibras.app.suggestions.rules;

import ak.dev.nibras.app.suggestions.rules.SuggestionRules.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/** The Appendix B cases that matter most on the server, beyond golden.json. */
class SuggestionRulesTest {

    static final long NOW = 1_798_372_800_000L;   // 2026-12-27T12:00:00Z
    static final long DAY = 86_400_000L;

    static Candidate c(String id, int mutual, boolean blocked, Long dismissedAt, long followers, double engagement, int posts) {
        return new Candidate(id, mutual, false, 0, false, false, 0, followers, 200, posts, engagement, false, false, 0, true,
                false, blocked, false, false, false, false, false, dismissedAt, false);
    }

    @Test
    void dismissed_for_sixty_days_then_back() {
        assertThat(SuggestionRules.ineligibleReason(c("x", 1, false, NOW - 59 * DAY, 50, 0.05, 5), NOW, SuggestionRules.DEFAULT_POLICY)).isEqualTo(Ineligible.DISMISSED);
        assertThat(SuggestionRules.ineligibleReason(c("x", 1, false, NOW - 60 * DAY, 50, 0.05, 5), NOW, SuggestionRules.DEFAULT_POLICY)).isNull();
    }

    @Test
    void popularity_alone_cannot_beat_a_real_connection() {
        double star = SuggestionRules.relationScore(c("s", 0, false, null, 5_000_000, 0.05, 5), SuggestionRules.DEFAULT_WEIGHTS);
        double friend = SuggestionRules.relationScore(c("f", 3, false, null, 20, 0.05, 5), SuggestionRules.DEFAULT_WEIGHTS);
        assertThat(friend).isGreaterThan(star);
    }

    @Test
    void every_fourth_slot_is_famous_and_nobody_twice() {
        List<Candidate> in = new ArrayList<>();
        IntStream.range(0, 8).forEach(i -> in.add(c("p" + i, 10 - i, false, null, 50, 0.05, 5)));
        in.add(c("s1", 0, false, null, 100_000, 0.05, 20));
        in.add(c("s2", 0, false, null, 99_000, 0.05, 20));
        List<Suggestion> out = SuggestionRules.buildSuggestions(in, new BuildOptions(9, 4, 99, NOW));
        assertThat(out.get(3).id()).isEqualTo("s1");
        assertThat(out.get(7).id()).isEqualTo("s2");
        assertThat(out.stream().map(Suggestion::id).distinct().count()).isEqualTo(out.size());
    }

    @Test
    void blocked_never_appears_whatever_the_score() {
        List<Suggestion> out = SuggestionRules.buildSuggestions(List.of(
                c("good", 1, false, null, 50, 0.05, 5), c("blocked", 99, true, null, 50, 0.05, 5)), new BuildOptions(10, 4, 6, NOW));
        assertThat(out).extracting(Suggestion::id).containsExactly("good");
    }

    @Test
    void one_push_a_day_but_follow_back_is_not_counted() {
        Map<NotifKind, Boolean> on = new EnumMap<>(NotifKind.class);
        for (NotifKind k : NotifKind.values()) on.put(k, true);
        NotifContext busy = new NotifContext(NOW, 180, 22, 8, on, false, 5, Map.of(), Map.of(), 0);
        assertThat(SuggestionRules.decideNotification(NotifKind.WEEKLY_SUGGESTIONS, busy).why()).isEqualTo(SkipWhy.CAP);
        assertThat(SuggestionRules.decideNotification(NotifKind.FOLLOW_BACK, busy).action()).isEqualTo(Action.SEND);
    }

    @Test
    void age_groups_must_match_and_a_legacy_null_counts_as_adult() {
        assertThat(SuggestionRules.ageGroupMismatch("adult", "minor")).isTrue();
        assertThat(SuggestionRules.ageGroupMismatch("minor", "adult")).isTrue();
        assertThat(SuggestionRules.ageGroupMismatch("minor", "minor")).isFalse();
        assertThat(SuggestionRules.ageGroupMismatch("adult", "adult")).isFalse();
        assertThat(SuggestionRules.ageGroupMismatch(null, "adult")).isFalse();
        assertThat(SuggestionRules.ageGroupMismatch("adult", null)).isFalse();
        assertThat(SuggestionRules.ageGroupMismatch(null, null)).isFalse();
        // an unknown account is never shown to a minor, and a minor is never shown to an unknown one
        assertThat(SuggestionRules.ageGroupMismatch("minor", null)).isTrue();
        assertThat(SuggestionRules.ageGroupMismatch(null, "minor")).isTrue();
        assertThat(SuggestionRules.ageGroupMismatch("minor", "")).isTrue();
        assertThat(SuggestionRules.ageGroupMismatch("minor", "weird")).isTrue();
    }

    @Test
    void a_mismatch_makes_a_candidate_ineligible_with_the_age_group_reason() {
        Candidate mismatched = new Candidate("x", 3, false, 0, false, false, 0, 50, 200, 5, 0.05, false, false, 0, true,
                false, false, false, false, false, false, SuggestionRules.ageGroupMismatch("adult", "minor"), null, false);
        assertThat(SuggestionRules.ineligibleReason(mismatched, NOW, SuggestionRules.DEFAULT_POLICY)).isEqualTo(Ineligible.AGE_GROUP);
        assertThat(SuggestionRules.buildSuggestions(List.of(mismatched), new BuildOptions(10, 4, 6, NOW))).isEmpty();
    }
}
