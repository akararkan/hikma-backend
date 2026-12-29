package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.guest.events.GuestVisibilityChangedPublisher;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.post.search.service.PostSearchService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Edit / delete own posts, Wave 2 (o): a late rescan, a released hold or an overturned limit must never resurrect a post its author
 * deleted (it would come back to life in search and on every feed), and never re-limit it either. A restore re-evaluates nothing.
 */
@SuppressWarnings("unchecked")
class DeletedPostNotTouchedByModerationTest {

    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final PostSearchService search = mock(PostSearchService.class);
    final GuestVisibilityChangedPublisher guest = mock(GuestVisibilityChangedPublisher.class);
    final PostTextEffect effect = new PostTextEffect(posts, search, provider(null), provider(guest), provider(null));
    final UUID id = UUID.randomUUID();

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    private static TextModerationService.Verdict verdict(String action) {
        return new TextModerationService.Verdict(action, UUID.randomUUID(), "mod." + action, true, false, true, false, true, "caption", "en", "enforce", null);
    }

    private void deleted(Boolean limited) {
        PostByIdEntity p = PostByIdEntity.builder().id(id).authorId(UUID.randomUUID()).status("DELETED").statusBeforeDelete("PUBLISHED")
                .textContent("kept for the restore").limited(limited).createdAt(Instant.now()).build();
        when(posts.findById(id)).thenReturn(Optional.of(p));
    }

    @Test
    void everyKindOfLateVerdictLeavesADeletedPostAlone() {
        deleted(null);
        for (String action : new String[]{"limit", "hold", "block", "escalate", "allow", "nudge"}) effect.raise("POST", id.toString(), verdict(action));
        verify(posts, never()).setStatus(any(), any());
        verify(posts, never()).setLimited(any(), any());
        verifyNoInteractions(search, guest);
    }

    @Test
    void anOverturnedHoldOrLimitNeverBringsADeletedPostBack() {
        deleted(Boolean.TRUE);
        effect.release("POST", id.toString(), "hold");
        effect.release("POST", id.toString(), "limit");
        effect.release("POST", id.toString(), "block");
        verify(posts, never()).setStatus(any(), any());
        verify(posts, never()).setLimited(any(), any());
        verifyNoInteractions(search, guest);
    }

    @Test
    void aDeletedPostIsNotRescanned() {
        deleted(null);
        assertThat(effect.load("POST", id.toString())).isEmpty();
    }
}
