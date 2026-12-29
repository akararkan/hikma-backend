package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.moderation.service.ContentModerationService;
import ak.dev.nibras.app.moderation.service.ModerationOutcome;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.cassandra.service.CloseFriendsService;
import ak.dev.nibras.app.post.enums.StoryLifetime;
import ak.dev.nibras.app.user.repository.UserFollowRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The two hooks the playback work added to {@link CassandraStoryService}: the audience guard in {@code canView} and the tray index. */
class StoryServiceHooksTest {

    CassandraStoryService stories;
    final StoryAudienceGuard guard = mock(StoryAudienceGuard.class);
    final StoryActiveIndex index = mock(StoryActiveIndex.class);
    final UserFollowRepository follows = mock(UserFollowRepository.class);
    final UUID author = UUID.randomUUID(), viewer = UUID.randomUUID();

    @BeforeEach
    void wire() {
        stories = mock(CassandraStoryService.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(stories, "userFollowRepo", follows);
        ReflectionTestUtils.setField(stories, "closeFriendsService", mock(CloseFriendsService.class));
        stories.setPrivateAccounts(ak.dev.nibras.app.user.privacy.PrivateAccounts.NONE);   // a mock skips field initialisers
        stories.setAudienceGuard(guard);
        stories.setTrayIndex(index);
    }

    StoryByAuthorEntity story(String visibility) {
        return StoryByAuthorEntity.builder().authorId(author).storyId(UUID.randomUUID()).visibility(visibility).build();
    }

    @Test
    void aStoryHiddenFromThisViewerIsNotVisibleWhateverTheAudience() {
        when(guard.isHiddenFrom(author, viewer)).thenReturn(true);
        assertThat(stories.canView(story("PUBLIC"), viewer)).isFalse();
        assertThat(stories.canView(story("PUBLIC"), UUID.randomUUID())).isTrue();      // someone else still sees it
    }

    @Test
    void theAuthorAndAnonymousCallersSkipTheHideCheck() {
        assertThat(stories.canView(story("PUBLIC"), author)).isTrue();
        assertThat(stories.canView(story("PUBLIC"), null)).isTrue();
        verify(guard, never()).isHiddenFrom(any(), any());
    }

    @Test
    void ifTheGuardFailsTheStoryStaysHidden() {
        when(guard.isHiddenFrom(author, viewer)).thenThrow(new IllegalStateException("cassandra down"));
        assertThat(stories.canView(story("PUBLIC"), viewer)).isFalse();                // fail closed
    }

    @Test
    void withoutAGuardTheOldRulesApplyUnchanged() {
        stories.setAudienceGuard(null);
        assertThat(stories.canView(story("PUBLIC"), viewer)).isTrue();
        when(follows.isFollowing(viewer, author)).thenReturn(true);
        assertThat(stories.canView(story("FOLLOWERS_ONLY"), viewer)).isTrue();
        assertThat(stories.canView(story("ONLY_ME"), viewer)).isFalse();
    }

    @Test
    void publishingRefreshesTheTrayIndexAndDeletingDoes() {
        ContentModerationService moderation = mock(ContentModerationService.class);
        ModerationOutcome ok = mock(ModerationOutcome.class);
        when(ok.held()).thenReturn(false);
        when(moderation.submitOrThrow(any())).thenReturn(ok);
        ReflectionTestUtils.setField(stories, "contentModeration", moderation);
        ReflectionTestUtils.setField(stories, "cassandraOps", mock(CassandraOperations.class));

        StoryByAuthorEntity made = stories.createStory(author, "IMAGE", "PUBLIC", "https://m/x.jpg", null, null, StoryLifetime.DEFAULT);
        assertThat(made.getAuthorId()).isEqualTo(author);
        verify(index).refresh(author);

        // delete: the lookup row decides who the author is
        StoryLookupRepository lookup = mock(StoryLookupRepository.class);
        StoryByAuthorRepository repo = mock(StoryByAuthorRepository.class);
        ReflectionTestUtils.setField(stories, "storyLookupRepo", lookup);
        ReflectionTestUtils.setField(stories, "storyRepo", repo);
        ReflectionTestUtils.setField(stories, "closeFriendsService", mock(CloseFriendsService.class));
        ReflectionTestUtils.setField(stories, "trayPublisher", mock(ak.dev.nibras.app.post.realtime.StoryTrayRealtimePublisher.class));
        ReflectionTestUtils.setField(stories, "pollService", mock(ak.dev.nibras.app.post.cassandra.service.CassandraStoryPollService.class));
        UUID id = made.getStoryId();
        when(lookup.findById(id)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(id).authorId(author)
                .createdAt(Instant.now()).visibility("ONLY_ME").build()));
        stories.deleteStory(id, author);
        verify(index, org.mockito.Mockito.times(2)).refresh(author);                       // after publish and after delete
    }

    @Test
    void anIndexFailureNeverBreaksPublishing() {
        org.mockito.Mockito.doThrow(new IllegalStateException("index down")).when(index).refresh(any());
        ContentModerationService moderation = mock(ContentModerationService.class);
        ModerationOutcome ok = mock(ModerationOutcome.class);
        when(moderation.submitOrThrow(any())).thenReturn(ok);
        ReflectionTestUtils.setField(stories, "contentModeration", moderation);
        ReflectionTestUtils.setField(stories, "cassandraOps", mock(CassandraOperations.class));
        assertThat(stories.createStory(author, "IMAGE", "PUBLIC", "https://m/x.jpg", null, null, StoryLifetime.DEFAULT)).isNotNull();
    }
}
