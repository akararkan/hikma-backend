package ak.dev.nibras.app.guest.api;

import ak.dev.nibras.app.guest.rules.GuestRules;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/** The DTOs are allow-lists: this test pins the exact field names (docs/guest/BRIEF.md 5.3) and proves no private field can appear. */
class GuestDtosSchemaTest {

    private static List<String> fields(Class<?> c) {
        List<String> out = new ArrayList<>();
        for (RecordComponent rc : c.getRecordComponents()) out.add(rc.getName());
        return out;
    }

    /** Words that must never be a field of a public answer, wherever they appear. */
    private static final Set<String> FORBIDDEN = Set.of("email", "phone", "phoneNumber", "birthDate", "dateOfBirth", "birthday", "age", "ageGroup", "lastSeen", "lastSeenAt",
            "moderation", "moderationStatus", "status", "visibility", "audience", "isFollowing", "following", "followedByMe", "liked", "likedByMe", "saved", "savedByMe",
            "reaction", "myReaction", "viewerState", "blocked", "muted", "role", "roles", "password", "token", "ip", "deviceId", "reportCount", "flagged", "private", "isPrivate",
            "minor", "isMinor", "ownerSearchIndexable", "searchIndexable", "noindex", "postsHidden", "internalId");

    @Test
    void profileIsTheNineBriefFieldsPlusIndexable() {
        assertThat(fields(GuestDtos.ProfileCard.class)).containsExactlyElementsOf(
                new ArrayList<>(GuestRules.PUBLIC_PROFILE_KEYS) {{ add("indexable"); }});
        assertThat(GuestRules.PUBLIC_PROFILE_KEYS).hasSize(9);
    }

    @Test
    void exactShapes() {
        assertThat(fields(GuestDtos.AuthorCard.class)).containsExactly("id", "username", "displayName", "avatarUrl", "verified");
        assertThat(fields(GuestDtos.PostCard.class)).containsExactly("id", "kind", "caption", "language", "likeCount", "commentCount", "publishedAt", "indexable", "media", "tags", "author");
        assertThat(fields(GuestDtos.MediaItem.class)).containsExactly("position", "kind", "url", "width", "height", "durationMs", "thumbnailUrl", "hlsUrl");
        assertThat(fields(GuestDtos.Comment.class)).containsExactly("id", "body", "createdAt", "author");
        assertThat(fields(GuestDtos.PersonItem.class)).containsExactly("id", "username", "displayName", "avatarUrl", "verified", "followersCount");
        assertThat(fields(GuestDtos.TagCount.class)).containsExactly("tag", "displayName", "postCount");
        assertThat(fields(GuestDtos.TagItem.class)).containsExactly("tag", "displayName");
        assertThat(fields(GuestDtos.Page.class)).containsExactly("items", "next");
    }

    @Test
    void noPrivateFieldAnywhere() {
        Set<String> all = new TreeSet<>();
        for (Class<?> c : GuestDtos.class.getDeclaredClasses()) all.addAll(fields(c));
        assertThat(all).doesNotContainAnyElementsOf(FORBIDDEN);
    }
}
