package ak.dev.nibras.app.feed.social;

import ak.dev.nibras.app.feed.social.EligibilityService.*;
import ak.dev.nibras.app.feed.store.FeedPreferenceStore;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.feed.store.ProfileLookup.Profile;
import ak.dev.nibras.app.settings.privacy.service.MuteService;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The hard gate (spec §6, §17, rule 1) — acceptance #5, #7, #15. */
class EligibilityServiceTest {

    private final UUID viewer = UUID.randomUUID();
    private final UUID author = UUID.randomUUID();
    private final ProfileLookup profiles = mock(ProfileLookup.class);
    private final EligibilityService svc = new EligibilityService(mock(UserBlockRepository.class), mock(MuteService.class),
            mock(FeedPreferenceStore.class), profiles);

    private ViewerFilter filter(Set<UUID> blocked, Set<UUID> muted, Set<UUID> hiddenPosts, Set<UUID> hiddenAuthors, Set<Integer> hiddenTopics) {
        return new ViewerFilter(viewer, blocked, muted, Set.of(), hiddenPosts, hiddenAuthors, hiddenTopics, Set.of(), Set.of());
    }

    private PostFacts post(UUID id, String status, String vis, Integer topic) {
        return new PostFacts(id, author, status, vis, topic, "POST");
    }

    private Set<UUID> run(ViewerFilter f, Set<UUID> followed, PostFacts p, boolean authorActive, Map<UUID, Denial> denied) {
        when(profiles.bulk(any())).thenReturn(Map.of(author, new Profile(author, "a", "A", null, "USER", false, authorActive, "en", null)));
        return svc.eligiblePosts(f, List.of(p), followed, denied);
    }

    private ViewerFilter none() { return filter(Set.of(), Set.of(), Set.of(), Set.of(), Set.of()); }

    @Test @DisplayName("a public, published post by an active author is eligible")
    void ok() {
        UUID id = UUID.randomUUID();
        assertThat(run(none(), Set.of(), post(id, "PUBLISHED", "PUBLIC", null), true, null)).containsExactly(id);
        assertThat(run(none(), Set.of(), post(id, null, null, null), true, null)).containsExactly(id);   // legacy rows
    }

    @Test @DisplayName("#5 a followers-only post is not eligible for someone who does not follow the author")
    void followersOnly() {
        UUID id = UUID.randomUUID();
        Map<UUID, Denial> d = new HashMap<>();
        assertThat(run(none(), Set.of(), post(id, "PUBLISHED", "FOLLOWERS_ONLY", null), true, d)).isEmpty();
        assertThat(d.get(id)).isEqualTo(Denial.AUDIENCE);
        assertThat(run(none(), Set.of(author), post(id, "PUBLISHED", "FOLLOWERS_ONLY", null), true, null)).containsExactly(id);
    }

    @Test @DisplayName("ONLY_ME is never eligible for anyone but the author")
    void onlyMe() {
        UUID id = UUID.randomUUID();
        assertThat(run(none(), Set.of(author), post(id, "PUBLISHED", "ONLY_ME", null), true, null)).isEmpty();
        ViewerFilter asAuthor = new ViewerFilter(author, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        when(profiles.bulk(any())).thenReturn(Map.of(author, new Profile(author, "a", "A", null, "USER", false, true, "en", null)));
        assertThat(svc.eligiblePosts(asAuthor, List.of(post(id, "PUBLISHED", "ONLY_ME", null)), Set.of(), null)).containsExactly(id);
    }

    @Test @DisplayName("#15 deleted, removed, held and draft posts are excluded")
    void notPublished() {
        UUID id = UUID.randomUUID();
        for (String st : List.of("DELETED", "REMOVED", "PENDING_REVIEW", "DRAFT", "ARCHIVED")) {
            assertThat(run(none(), Set.of(), post(id, st, "PUBLIC", null), true, null)).as(st).isEmpty();
        }
    }

    @Test @DisplayName("#7 blocked and muted authors are excluded")
    void blockedMuted() {
        UUID id = UUID.randomUUID();
        assertThat(run(filter(Set.of(author), Set.of(), Set.of(), Set.of(), Set.of()), Set.of(author), post(id, "PUBLISHED", "PUBLIC", null), true, null)).isEmpty();
        assertThat(run(filter(Set.of(), Set.of(author), Set.of(), Set.of(), Set.of()), Set.of(author), post(id, "PUBLISHED", "PUBLIC", null), true, null)).isEmpty();
    }

    @Test @DisplayName("suspended or deactivated authors are excluded")
    void inactiveAuthor() {
        UUID id = UUID.randomUUID();
        assertThat(run(none(), Set.of(), post(id, "PUBLISHED", "PUBLIC", null), false, null)).isEmpty();
    }

    @Test @DisplayName("hidden posts, 'not interested' authors and hidden topics are respected everywhere")
    void explicitPreferences() {
        UUID id = UUID.randomUUID();
        assertThat(run(filter(Set.of(), Set.of(), Set.of(id), Set.of(), Set.of()), Set.of(), post(id, "PUBLISHED", "PUBLIC", null), true, null)).isEmpty();
        assertThat(run(filter(Set.of(), Set.of(), Set.of(), Set.of(author), Set.of()), Set.of(), post(id, "PUBLISHED", "PUBLIC", null), true, null)).isEmpty();
        assertThat(run(filter(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(9)), Set.of(), post(id, "PUBLISHED", "PUBLIC", 9), true, null)).isEmpty();
        assertThat(run(filter(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(9)), Set.of(), post(id, "PUBLISHED", "PUBLIC", 10), true, null)).containsExactly(id);
    }
}
