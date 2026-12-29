package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.media.service.MediaIngestService;
import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryInHighlightEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryLookupEntity;
import ak.dev.nibras.app.post.cassandra.repository.HighlightByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryInHighlightRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryPollService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.realtime.StoryTrayRealtimePublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.Answers.CALLS_REAL_METHODS;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Highlight items snapshot the story's mediaUrl/thumbnailUrl — the same stored file — so an author deleting a story
 * that a highlight still shows must keep its media (the frame would go blank otherwise). A takedown (moderation
 * rejection, admin removal) still deletes it.
 */
class StoryDeleteHighlightMediaTest {

    final UUID author = UUID.randomUUID(), storyId = UUID.randomUUID(), asset = UUID.randomUUID(), highlight = UUID.randomUUID();
    CassandraStoryService stories;
    MediaIngestService media = mock(MediaIngestService.class);
    HighlightByAuthorRepository highlights = mock(HighlightByAuthorRepository.class);
    StoryInHighlightRepository items = mock(StoryInHighlightRepository.class);

    @BeforeEach
    void wire() {
        stories = mock(CassandraStoryService.class, CALLS_REAL_METHODS);
        StoryLookupRepository lookup = mock(StoryLookupRepository.class);
        StoryByAuthorRepository repo = mock(StoryByAuthorRepository.class);
        ReflectionTestUtils.setField(stories, "storyLookupRepo", lookup);
        ReflectionTestUtils.setField(stories, "storyRepo", repo);
        ReflectionTestUtils.setField(stories, "mediaIngest", media);
        ReflectionTestUtils.setField(stories, "trayPublisher", mock(StoryTrayRealtimePublisher.class));
        ReflectionTestUtils.setField(stories, "pollService", mock(CassandraStoryPollService.class));
        ReflectionTestUtils.setField(stories, "highlightRepo", highlights);
        ReflectionTestUtils.setField(stories, "storyInHighlightRepo", items);
        when(lookup.findById(storyId)).thenReturn(Optional.of(StoryLookupEntity.builder().storyId(storyId).authorId(author)
                .createdAt(Instant.now()).visibility("ONLY_ME").build()));
        when(repo.activeStories(author)).thenReturn(List.of(StoryByAuthorEntity.builder().authorId(author).storyId(storyId)
                .mediaAssetId(asset.toString()).build()));
        when(highlights.listFor(author)).thenReturn(List.of(HighlightByAuthorEntity.builder().authorId(author)
                .highlightId(highlight).displayOrder(0).build()));
    }

    private void inHighlight(boolean yes) {
        when(items.listFor(highlight)).thenReturn(yes
                ? List.of(StoryInHighlightEntity.builder().highlightId(highlight).storyId(storyId).createdAt(Instant.now()).build())
                : List.of());
    }

    @Test
    void anAuthorDeleteKeepsMediaAHighlightStillShows() {
        inHighlight(true);
        stories.deleteStory(storyId, author);
        verify(media, never()).deleteAsset(any());
    }

    @Test
    void anAuthorDeleteOfAStoryInNoHighlightDeletesItsMedia() {
        inHighlight(false);
        stories.deleteStory(storyId, author);
        verify(media).deleteAsset(asset);
    }

    @Test
    void aTakedownDeletesTheMediaEvenWhenAHighlightShowsIt() {
        inHighlight(true);
        stories.deleteStory(storyId, author, true);
        verify(media).deleteAsset(asset);
    }

    @Test
    void ifTheHighlightCheckFailsTheMediaIsKept() {
        when(highlights.listFor(author)).thenThrow(new IllegalStateException("cassandra down"));
        stories.deleteStory(storyId, author);
        verify(media, never()).deleteAsset(any());
    }
}
