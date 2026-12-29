package ak.dev.nibras.app.suggestions.data;

import ak.dev.nibras.app.suggestions.rules.SuggestionRules;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Static guarantees about the SQL (the behaviour itself is src/test/sql/suggestions_test.py). */
class SuggestionQueriesTest {

    static List<String> all() throws Exception {
        List<String> out = new ArrayList<>();
        for (Field f : SuggestionQueries.class.getDeclaredFields()) {
            if (f.getType() == String.class && Modifier.isStatic(f.getModifiers()) && Modifier.isFinal(f.getModifiers())) {
                f.setAccessible(true);
                out.add((String) f.get(null));
            }
        }
        return out;
    }

    @Test
    void cursor_paging_only_never_offset() throws Exception {
        assertThat(all()).isNotEmpty().allSatisfy(sql -> assertThat(sql.toUpperCase()).doesNotContain("OFFSET"));
    }

    @Test
    void popular_thresholds_match_the_rules() {
        SuggestionRules.Famous f = SuggestionRules.DEFAULT_POLICY.famous();
        assertThat(SuggestionQueries.S3_POPULAR)
                .contains("s.followers_count >= " + f.minFollowers())
                .contains("interval '" + f.minAccountAgeDays() + " days'")
                .contains("s.posts_30d >= " + f.minPosts30d())
                .contains("s.engagement_rate >= " + f.minEngagement());
        assertThat(SuggestionQueries.S1_FRIENDS_OF_FRIENDS).contains("interval '" + SuggestionRules.DEFAULT_POLICY.dismissCooldownDays() + " days'");
    }

    @Test
    void every_list_filters_blocks_both_ways() {
        for (String sql : List.of(SuggestionQueries.S1_FRIENDS_OF_FRIENDS, SuggestionQueries.S2_FOLLOW_BACK, SuggestionQueries.S3_POPULAR)) {
            assertThat(sql).contains("b.blocker_id = :me AND b.blocked_id").contains("AND b.blocked_id = :me");
        }
    }
}
