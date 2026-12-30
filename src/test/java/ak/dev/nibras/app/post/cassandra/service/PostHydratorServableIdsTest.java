package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.user.privacy.PrivateAccounts;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.*;

/** The counting rule of Your activity: a target counts only when the same hydrator would show it (published, author visible, audience ok). */
class PostHydratorServableIdsTest {

    final PostByIdRepository postRepo = mock(PostByIdRepository.class);
    final PostHydrator hydrator = new PostHydrator(mock(UserRepository.class), mock(ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService.class),
            mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class), postRepo, mock(PostCounterRepository.class),
            mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class), mock(CommentReactionRepository.class), mock(SaveLookupRepository.class));
    final UUID viewer = UUID.randomUUID(), author = UUID.randomUUID(), privateAuthor = UUID.randomUUID();

    private PostByIdEntity p(UUID author, String status, String visibility) {
        return PostByIdEntity.builder().id(UUID.randomUUID()).authorId(author).status(status).visibility(visibility).build();
    }

    @BeforeEach void wire() {
        hydrator.setPrivateAccounts(new PrivateAccounts() {
            @Override public boolean isPrivate(UUID userId) { return privateAuthor.equals(userId); }
            @Override public Set<UUID> privateAmong(Collection<UUID> ids) { Set<UUID> s = new HashSet<>(ids); s.retainAll(Set.of(privateAuthor)); return s; }
            @Override public Set<UUID> hiddenFor(UUID v, Collection<UUID> owners) { return privateAmong(owners); }
        });
    }

    @Test void onlyServablePostsAreReturnedWithTheirAuthor() {
        PostByIdEntity ok = p(author, "PUBLISHED", "PUBLIC"), legacy = p(author, null, "PUBLIC"), deleted = p(author, "DELETED", "PUBLIC"),
                held = p(author, "PENDING_REVIEW", "PUBLIC"), removed = p(author, "REMOVED", "PUBLIC"), hiddenAuthor = p(privateAuthor, "PUBLISHED", "PUBLIC"),
                onlyMe = p(author, "PUBLISHED", "PRIVATE");
        UUID missing = UUID.randomUUID();
        when(postRepo.findAllById(anyCollection())).thenReturn(List.of(ok, legacy, deleted, held, removed, hiddenAuthor, onlyMe));
        when(postRepo.findAllById(anySet())).thenReturn(List.of(ok, legacy, deleted, held, removed, hiddenAuthor, onlyMe));
        Map<UUID, UUID> out = hydrator.servableIds(viewer, List.of(ok.getId(), legacy.getId(), deleted.getId(), held.getId(), removed.getId(),
                hiddenAuthor.getId(), onlyMe.getId(), missing));
        assertThat(out).containsOnlyKeys(ok.getId(), legacy.getId());
        assertThat(out.get(ok.getId())).isEqualTo(author);
    }

    @Test void theAuthorSeesTheirOwnOnlyMePostAsServable() {
        PostByIdEntity mine = p(viewer, "PUBLISHED", "PRIVATE");
        when(postRepo.findAllById(anyCollection())).thenReturn(List.of(mine));
        when(postRepo.findAllById(anySet())).thenReturn(List.of(mine));
        assertThat(hydrator.servableIds(viewer, List.of(mine.getId()))).containsOnlyKeys(mine.getId());
    }

    @Test void emptyInputReadsNothing() {
        assertThat(hydrator.servableIds(viewer, List.of())).isEmpty();
        assertThat(hydrator.servableIds(viewer, null)).isEmpty();
        verifyNoInteractions(postRepo);
    }
}
