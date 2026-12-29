package ak.dev.nibras.app.post.story;

import ak.dev.nibras.app.feed.reels.viewer.ReelMetaStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StorySocialServiceTest {

    final StoryMuteRepository mutes = mock(StoryMuteRepository.class);
    final StoryHiddenFromRepository hidden = mock(StoryHiddenFromRepository.class);
    final ReelMetaStore people = mock(ReelMetaStore.class);
    final StoryTrayCache cache = new StoryTrayCache();
    final StorySocialService svc = new StorySocialService(mutes, hidden, people, cache);
    final UUID me = UUID.randomUUID(), other = UUID.randomUUID();

    @Test
    void muteAndUnmuteChangeTheTrayAtOnce() {
        cache.put(me, new StoryDtos.Tray(java.time.Instant.now(), List.of()));
        svc.mute(me, other);
        verify(mutes).save(any(StoryMute.class));
        assertThat(cache.get(me)).isNull();
        cache.put(me, new StoryDtos.Tray(java.time.Instant.now(), List.of()));
        svc.unmute(me, other);
        verify(mutes).remove(me, other);
        assertThat(cache.get(me)).isNull();
    }

    @Test
    void youCannotMuteOrHideFromYourself() {
        svc.mute(me, me);
        svc.hideFrom(me, me);
        verify(mutes, never()).save(any());
        verify(hidden, never()).save(any());
    }

    @Test
    void hiddenFromIsAPointCheckAndTheAuthorIsNeverHiddenFromThemselves() {
        when(hidden.find(me, other)).thenReturn(Optional.of(StoryHiddenFrom.builder().build()));
        assertThat(svc.isHiddenFrom(me, other)).isTrue();
        assertThat(svc.isHiddenFrom(me, me)).isFalse();
        assertThat(svc.isHiddenFrom(me, null)).isFalse();
        assertThat(svc.isHiddenFrom(other, me)).isFalse();
    }

    @Test
    void listsCarryThePersonDetails() {
        when(mutes.forViewer(me)).thenReturn(List.of(StoryMute.builder().viewerId(me).authorId(other).build()));
        when(people.people(anyCollection())).thenReturn(Map.of(other, new ReelMetaStore.Person(other, "omar", "Omar", "a", false, false, true)));
        assertThat(svc.mutedList(me)).extracting(StoryDtos.Muted::handle).containsExactly("omar");
        assertThat(svc.mutedAuthors(me)).isEqualTo(Set.of(other));
        assertThat(svc.mutedAuthors(null)).isEmpty();
    }
}
