package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.BadRequestException;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryViewEntity;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryRealtimePublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.cassandra.core.CassandraOperations;
import org.springframework.data.cassandra.core.EntityWriteResult;
import org.springframework.data.cassandra.core.InsertOptions;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StorySeenServiceTest {

    @Mock StoryLookupRepository lookup;
    @Mock CassandraOperations ops;
    @Mock CassandraStoryService storyService;
    @Mock ChatSettingsService chatSettings;
    @Mock RateLimiter rateLimiter;
    @Mock StoryRealtimePublisher realtime;

    final StoryTrayCache cache = new StoryTrayCache();
    final StoryPlaybackProperties props = new StoryPlaybackProperties();
    StorySeenService svc;

    final UUID viewer = UUID.randomUUID();
    final UUID author = UUID.randomUUID();
    final Instant now = Instant.now();

    @BeforeEach
    void wire() {
        svc = new StorySeenService(lookup, ops, storyService, chatSettings, cache, rateLimiter, props, realtime);
        when(chatSettings.readReceiptsEnabled(viewer)).thenReturn(true);
        when(storyService.canViewStory(any(), eq(viewer))).thenReturn(true);
        applied(true);
    }

    void applied(boolean wasApplied) {
        EntityWriteResult<StorySeen> r = mock(EntityWriteResult.class);
        when(r.wasApplied()).thenReturn(wasApplied);
        when(ops.insert(any(StorySeen.class), any(InsertOptions.class))).thenReturn(r);
    }

    UUID story(UUID by, Instant expires) {
        UUID id = UUID.randomUUID();
        when(lookup.findById(id)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(id).authorId(by)
                .createdAt(now.minusSeconds(60)).expiresAt(expires).visibility("PUBLIC").build()));
        return id;
    }

    @Test
    void aFirstViewIsMarkedSeenLoggedForTheAuthorAndInvalidatesTheTray() {
        UUID s = story(author, now.plusSeconds(3_600));
        cache.put(viewer, new StoryDtos.Tray(now, List.of()));

        StoryDtos.SeenResult r = svc.markSeen(viewer, List.of(s));

        assertThat(r).isEqualTo(new StoryDtos.SeenResult(1, 1, true));
        verify(ops).insert(any(StoryViewEntity.class), any(InsertOptions.class));           // the author's viewers list
        assertThat(cache.get(viewer)).isNull();                                            // the tray reflects it at once
    }

    @Test
    void seeingItAgainIsHarmless() {
        UUID s = story(author, now.plusSeconds(3_600));
        applied(false);                                                                    // the LWT insert finds the row
        StoryDtos.SeenResult r = svc.markSeen(viewer, List.of(s));
        assertThat(r.requested()).isEqualTo(1);
        assertThat(r.newlySeen()).isZero();
        assertThat(r.trayChanged()).isFalse();
        verify(ops, never()).insert(any(StoryViewEntity.class), any(InsertOptions.class));  // never listed twice as a viewer
    }

    @Test
    void aBatchIsDedupedAndEachKindOfSkipIsCounted() {
        UUID ok1 = story(author, now.plusSeconds(3_600));
        UUID own = story(viewer, now.plusSeconds(3_600));
        UUID expired = story(author, now.minusSeconds(5));
        UUID hidden = story(author, now.plusSeconds(3_600));
        when(storyService.canViewStory(hidden, viewer)).thenReturn(false);
        UUID unknown = UUID.randomUUID();
        when(lookup.findById(unknown)).thenReturn(Optional.empty());

        StoryDtos.SeenResult r = svc.markSeen(viewer, new ArrayList<>(List.of(ok1, ok1, own, expired, hidden, unknown)));

        assertThat(r.requested()).isEqualTo(5);                                            // the duplicate collapsed
        assertThat(r.newlySeen()).isEqualTo(1);
        verify(ops, times(1)).insert(any(StorySeen.class), any(InsertOptions.class));
    }

    @Test
    void withReadReceiptsOffTheViewerIsSeenButNotListedForTheAuthor() {
        when(chatSettings.readReceiptsEnabled(viewer)).thenReturn(false);
        UUID s = story(author, now.plusSeconds(3_600));
        StoryDtos.SeenResult r = svc.markSeen(viewer, List.of(s));
        assertThat(r.newlySeen()).isEqualTo(1);                                            // their own ring still goes grey
        verify(ops, never()).insert(any(StoryViewEntity.class), any(InsertOptions.class));
    }

    @Test
    void theSeenRowOutlivesTheStoryByAnHourOnly() {
        UUID s = story(author, now.plusSeconds(7_200));
        svc.markSeen(viewer, List.of(s));
        ArgumentCaptor<InsertOptions> opts = ArgumentCaptor.forClass(InsertOptions.class);
        verify(ops).insert(any(StorySeen.class), opts.capture());
        long ttl = opts.getValue().getTtl().getSeconds();
        assertThat(ttl).isBetween(10_700L, 10_900L);
        assertThat(opts.getValue().isIfNotExists()).isTrue();
    }

    @Test
    void emptyAndOversizedBatchesAreRejected() {
        assertThatThrownBy(() -> svc.markSeen(viewer, List.of())).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> svc.markSeen(viewer, null)).isInstanceOf(BadRequestException.class);
        List<UUID> many = new ArrayList<>();
        for (int i = 0; i < 51; i++) many.add(UUID.randomUUID());
        assertThatThrownBy(() -> svc.markSeen(viewer, many)).isInstanceOf(BadRequestException.class);
    }

    @Test
    void markingAPersonSeenUsesTheirVisibleStories() {
        UUID s1 = story(author, now.plusSeconds(3_600)), s2 = story(author, now.plusSeconds(3_600));
        when(storyService.activeStoriesFor(author, viewer)).thenReturn(List.of(
                StoryByAuthorEntity.builder().storyId(s1).authorId(author).build(), StoryByAuthorEntity.builder().storyId(s2).authorId(author).build()));
        StoryDtos.SeenResult r = svc.markAuthorSeen(viewer, author);
        assertThat(r.requested()).isEqualTo(2);
        assertThat(r.newlySeen()).isEqualTo(2);
        when(storyService.activeStoriesFor(author, viewer)).thenReturn(List.of());
        assertThat(svc.markAuthorSeen(viewer, author)).isEqualTo(new StoryDtos.SeenResult(0, 0, false));
    }

    @Test
    void remainingLifetimeIsAtLeastOneSecond() {
        assertThat(StorySeenService.remaining(now.minusSeconds(10), now)).isEqualTo(1);
        assertThat(StorySeenService.remaining(null, now)).isEqualTo(86_400);
    }
}
