package ak.dev.nibras.app.notify;

import org.junit.jupiter.api.Test;
import java.util.Set;
import java.util.stream.Collectors;
import static org.assertj.core.api.Assertions.assertThat;

class NotificationCatalogueTest {

    @Test void keysAreUniqueAndFollowTheBrief() {
        Set<String> keys = java.util.Arrays.stream(NotificationCatalogue.values()).map(NotificationCatalogue::key).collect(Collectors.toSet());
        assertThat(keys).hasSize(NotificationCatalogue.values().length).contains(
                "chat.message", "chat.group_message", "chat.mention", "chat.request", "social.comment", "social.reply",
                "social.mention", "social.like", "social.follow", "social.follow_request", "social.follow_accepted",
                "social.tag", "story.reaction", "story.mention", "share.received", "content.published", "content.review",
                "friend.activity", "security.login", "system.announcement");
    }

    @Test void likesAreInboxOnlyByDefaultAndSecurityIsLocked() {
        assertThat(NotificationCatalogue.SOCIAL_LIKE.defaultPush()).isFalse();
        assertThat(NotificationSettingsCategory.LIKES.defaultInbox()).isTrue();
        assertThat(NotificationSettingsCategory.SECURITY.locked()).isTrue();
        assertThat(NotificationSettingsCategory.SUGGESTIONS.defaultPush()).isFalse();
        assertThat(NotificationSettingsCategory.SUGGESTIONS.defaultInbox()).isTrue();   // deviation from brief §5.1, see owner decision 29
    }

    @Test void priorities() {
        assertThat(NotificationCatalogue.CHAT_MESSAGE.priority()).isEqualTo(NotificationCatalogue.Priority.P0);
        assertThat(NotificationCatalogue.SECURITY_LOGIN.priority()).isEqualTo(NotificationCatalogue.Priority.P0);
        assertThat(NotificationCatalogue.CONTENT_REVIEW.priority()).isEqualTo(NotificationCatalogue.Priority.P0);
        assertThat(NotificationCatalogue.SOCIAL_LIKE.priority()).isEqualTo(NotificationCatalogue.Priority.P2);
        assertThat(NotificationCatalogue.FRIEND_ACTIVITY.priority()).isEqualTo(NotificationCatalogue.Priority.P3);
    }

    @Test void legacyKindsMapOntoCatalogueRows() {
        assertThat(NotificationCatalogue.forKind("POST_REACTED")).isEqualTo(NotificationCatalogue.SOCIAL_LIKE);
        assertThat(NotificationCatalogue.forKind("NEW_MESSAGE", true)).isEqualTo(NotificationCatalogue.CHAT_GROUP_MESSAGE);
        assertThat(NotificationCatalogue.forKind("NEW_MESSAGE", false)).isEqualTo(NotificationCatalogue.CHAT_MESSAGE);
        assertThat(NotificationCatalogue.forKind("FOLLOW_REQUEST")).isEqualTo(NotificationCatalogue.SOCIAL_FOLLOW_REQUEST);
        assertThat(NotificationCatalogue.forKind("ACCOUNT_WARNING")).isEqualTo(NotificationCatalogue.SECURITY_LOGIN);
        assertThat(NotificationCatalogue.forKind("SOUND_APPROVED")).isEqualTo(NotificationCatalogue.OTHER);
        assertThat(NotificationCatalogue.forKind(null)).isEqualTo(NotificationCatalogue.OTHER);
    }

    @Test void filtersSelectTabs() {
        assertThat(NotificationCatalogue.inFilter(NotificationCatalogue.Filter.FOLLOWERS))
                .containsExactlyInAnyOrder(NotificationCatalogue.SOCIAL_FOLLOW, NotificationCatalogue.SOCIAL_FOLLOW_REQUEST,
                        NotificationCatalogue.SOCIAL_FOLLOW_ACCEPTED);
        assertThat(NotificationCatalogue.inFilter(NotificationCatalogue.Filter.ALL)).hasSize(NotificationCatalogue.values().length);
        assertThat(NotificationCatalogue.inFilter(NotificationCatalogue.Filter.SHARES)).containsExactly(NotificationCatalogue.SHARE_RECEIVED);
    }

    @Test void everyCategoryOwnsAtLeastOneType() {
        for (NotificationSettingsCategory c : NotificationSettingsCategory.values()) assertThat(c.types()).as(c.name()).isNotEmpty();
    }
}
