package ak.dev.nibras.app.feed.reels;

import ak.dev.nibras.app.feed.api.FeedDtos.HeadlineDto;
import ak.dev.nibras.app.feed.core.ActionType;
import ak.dev.nibras.app.feed.core.RelationshipTier;
import ak.dev.nibras.app.feed.core.SocialModels.Actor;
import ak.dev.nibras.app.feed.core.SocialModels.StoryDecision;
import ak.dev.nibras.app.feed.core.StoryType;
import ak.dev.nibras.app.feed.api.FeedI18n;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** The Reels friend strip carries the same localized headline as the post feed ({@code i18nKey} + {@code params}). */
class ReelSocialHeadlineTest {

    private static StoryDecision decision(ActionType primary, int total, String... names) {
        List<Actor> actors = new ArrayList<>();
        for (String n : names) actors.add(new Actor(UUID.randomUUID(), n, null, RelationshipTier.MUTUAL, 1.0));
        return new StoryDecision(StoryType.FRIEND_REEL_ACTIVITY, primary, actors, total, List.of(), Set.of(), 1, 1, List.of(), false, List.of());
    }

    @Test void oneFriend() {
        ReelDtos.SocialContext s = ReelEngineService.socialOf(decision(ActionType.LIKE, 1, "Sara"));
        assertThat(s.primaryAction()).isEqualTo("LIKED");
        assertThat(s.headline().i18nKey()).isEqualTo("social.reel.liked.one");
        assertThat(s.headline().params()).containsEntry("name", "Sara");
    }

    @Test void twoFriendsAndManyFriends() {
        assertThat(ReelEngineService.socialOf(decision(ActionType.COMMENT, 2, "Sara", "Ali")).headline().i18nKey()).isEqualTo("social.reel.commented.two");
        HeadlineDto many = ReelEngineService.socialOf(decision(ActionType.SHARE, 5, "Sara", "Ali")).headline();
        assertThat(many.i18nKey()).isEqualTo("social.reel.shared.many");
        assertThat(many.params()).containsEntry("count", 3);
    }

    @Test void everyReelHeadlineKeyExistsInTheCatalogueInAllFourLanguages() {
        for (ActionType t : ActionType.values()) {
            for (int total : new int[]{1, 2, 4}) {
                String[] names = total == 1 ? new String[]{"A"} : new String[]{"A", "B"};
                String key = ReelEngineService.socialOf(decision(t, total, names)).headline().i18nKey();
                for (String lang : List.of("en", "ar", "ckb", "kmr")) {
                    assertThat(String.valueOf(FeedI18n.catalog(lang))).as(lang + " " + key).contains(key);
                }
            }
        }
    }

    @Test void wireShapeMatchesWhatTheAppsRead() throws Exception {
        String json = new ObjectMapper().writeValueAsString(ReelEngineService.socialOf(decision(ActionType.LIKE, 1, "Sara")));
        // mobile: s.headline.i18nKey / s.headline.params; web builds from actors when headline is missing
        assertThat(json).contains("\"headline\":{\"i18nKey\":\"social.reel.liked.one\"").contains("\"actors\"");
        assertThat(new ReelDtos.SocialContext("LIKED", List.of(), 0).headline()).isNull();   // old shape still constructible
    }
}
