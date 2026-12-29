package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.common.exception.UnauthorizedException;
import ak.dev.nibras.app.post.cassandra.controller.CassandraHighlightController;
import ak.dev.nibras.app.post.cassandra.controller.CassandraStoryController;
import ak.dev.nibras.app.post.cassandra.entity.HighlightByAuthorEntity;
import ak.dev.nibras.app.post.cassandra.entity.StoryInHighlightEntity;
import ak.dev.nibras.app.post.cassandra.repository.HighlightByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryByAuthorRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryInHighlightRepository;
import ak.dev.nibras.app.post.cassandra.repository.StoryLookupRepository;
import ak.dev.nibras.app.post.cassandra.service.CassandraHighlightService;
import ak.dev.nibras.app.post.cassandra.service.CassandraStoryService;
import ak.dev.nibras.app.post.dto.HighlightDtos;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Highlights and the legacy story read follow the stories' rules: token required, account rules, DTOs only. */
class HighlightReadTest {

    final HighlightByAuthorRepository highlightRepo = mock(HighlightByAuthorRepository.class);
    final StoryInHighlightRepository inHighlight = mock(StoryInHighlightRepository.class);
    final StoryReadGate gate = mock(StoryReadGate.class);
    final CassandraHighlightService service = new CassandraHighlightService(highlightRepo, inHighlight,
            mock(StoryLookupRepository.class), mock(StoryByAuthorRepository.class),
            mock(ak.dev.nibras.app.moderation.service.ContentModerationService.class), gate);
    final CassandraHighlightController controller = new CassandraHighlightController(service);

    final UUID author = UUID.randomUUID(), other = UUID.randomUUID(), viewer = UUID.randomUUID(), hl = UUID.randomUUID();
    final User me = mock(User.class);

    HighlightReadTest() { when(me.getId()).thenReturn(viewer); }

    HighlightByAuthorEntity row() {
        return HighlightByAuthorEntity.builder().authorId(author).displayOrder(0).highlightId(hl).title("T").coverUrl("c").createdAt(Instant.now()).build();
    }

    StoryInHighlightEntity story(UUID by) {
        return StoryInHighlightEntity.builder().highlightId(hl).createdAt(Instant.now()).storyId(UUID.randomUUID()).authorId(by)
                .storyType("IMAGE").mediaUrl("https://m/x.jpg").build();
    }

    @Test void bothHighlightReadsNeedAToken() {
        assertThatThrownBy(() -> controller.listFor(author, null)).isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> controller.storiesIn(hl, null)).isInstanceOf(UnauthorizedException.class);
        verify(highlightRepo, never()).listFor(any());
        verify(inHighlight, never()).listFor(any());
    }

    @Test void aReadableAuthorsHighlightsComeBackAsDtos() {
        when(gate.authorReadable(author, viewer)).thenReturn(true);
        when(highlightRepo.listFor(author)).thenReturn(List.of(row()));
        List<HighlightDtos.Highlight> out = controller.listFor(author, me);
        assertThat(out).hasSize(1);
        assertThat(out.get(0).title()).isEqualTo("T");
        assertThat(out.get(0).highlightId()).isEqualTo(hl);
    }

    @Test void aSuspendedBlockedOrPrivateAuthorHasNoVisibleHighlights() {
        when(gate.authorReadable(author, viewer)).thenReturn(false);
        when(highlightRepo.listFor(author)).thenReturn(List.of(row()));
        assertThat(controller.listFor(author, me)).isEmpty();
        verify(highlightRepo, never()).listFor(author);                      // not even read
    }

    @Test void storiesOfAHighlightAreFilteredPerAuthorAndLegacyRowsWithoutAnOwnerAreDropped() {
        when(gate.authorReadable(author, viewer)).thenReturn(true);
        when(gate.authorReadable(other, viewer)).thenReturn(false);
        StoryInHighlightEntity ok = story(author), shut = story(other), legacy = story(null);
        when(inHighlight.listFor(hl)).thenReturn(List.of(ok, shut, legacy));
        List<HighlightDtos.HighlightStory> out = controller.storiesIn(hl, me);
        assertThat(out).extracting(HighlightDtos.HighlightStory::storyId).containsExactly(ok.getStoryId());
    }

    @Test void noHighlightHandlerReturnsAStorageEntity() {
        for (Method m : CassandraHighlightController.class.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isPublic(m.getModifiers())) continue;
            String shape = m.getGenericReturnType().getTypeName();
            assertThat(shape).as(m.getName()).doesNotContain(".entity.");
            if (m.getGenericReturnType() instanceof ParameterizedType p) {
                assertThat(p.getTypeName()).as(m.getName()).doesNotContain(".entity.");
            }
        }
    }

    @Test void theLegacyAuthorStoryReadNeedsAToken() {
        CassandraStoryController c = new CassandraStoryController(mock(CassandraStoryService.class), null, null, null, null, null, null, null);
        assertThatThrownBy(() -> c.active(author, null)).isInstanceOf(UnauthorizedException.class);
    }

    @Test void theLegacyAuthorStoryReadAppliesTheAccountGate() {
        CassandraStoryService stories = mock(CassandraStoryService.class);
        CassandraStoryController c = new CassandraStoryController(stories, null, null, null, null, null, null, null);
        c.setReadGate(gate);
        when(gate.authorReadable(author, viewer)).thenReturn(false);
        assertThat(c.active(author, me)).isEmpty();
        verify(stories, never()).activeStoriesFor(any(), any());
        when(gate.authorReadable(author, viewer)).thenReturn(true);
        c.active(author, me);
        verify(stories).activeStoriesFor(author, viewer);
    }
}
