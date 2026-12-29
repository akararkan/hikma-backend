package ak.dev.nibras.app.post.cassandra.service;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.entity.SaveByUserEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.dto.PostResponse;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Edit / delete own posts, Wave 2 (l): a saved post its author deleted keeps its slot as an "unavailable" card; nothing of it is sent. */
class PostHydratorDeletedPostsTest {

    final PostByIdRepository postRepo = mock(PostByIdRepository.class);
    final PostHydrator hydrator = new PostHydrator(mock(UserRepository.class), mock(ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService.class),
            mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class), postRepo, mock(PostCounterRepository.class),
            mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class), mock(CommentReactionRepository.class), mock(SaveLookupRepository.class));
    final UUID me = UUID.randomUUID();

    private SaveByUserEntity save(UUID postId, Instant at) {
        return SaveByUserEntity.builder().userId(me).postId(postId).createdAt(at).build();
    }

    @Test
    void aDeletedSavedPostBecomesAnUnavailableCardAndAMissingOneIsDropped() {
        UUID deleted = UUID.randomUUID(), missing = UUID.randomUUID();
        Instant savedAt = Instant.parse("2026-12-05T12:00:00Z");
        PostByIdEntity row = PostByIdEntity.builder().id(deleted).authorId(UUID.randomUUID()).postType("EMBEDDED").status("DELETED")
                .statusBeforeDelete("PUBLISHED").textContent("the words of the deleted post").mediaUrls(List.of("/api/v1/media/a/1.webp")).build();
        when(postRepo.findAllById(anyCollection())).thenReturn(List.of(row));
        when(postRepo.findAllById(anySet())).thenReturn(List.of(row));

        List<PostResponse> out = hydrator.hydrateSavedPosts(List.of(save(deleted, savedAt), save(missing, savedAt.minusSeconds(5))));

        assertThat(out).hasSize(1);
        PostResponse card = out.get(0);
        assertThat(card.unavailable()).isTrue();
        assertThat(card.id()).isEqualTo(deleted);
        assertThat(card.postType()).isEqualTo("EMBEDDED");
        assertThat(card.savedAt()).isEqualTo(savedAt);
        assertThat(card.textContent()).isNull();
        assertThat(card.mediaUrls()).isNull();
        assertThat(card.author()).isNull();
        assertThat(card.toString()).doesNotContain("the words of the deleted post");
        assertThat(Set.of(card.authorId() == null)).containsOnly(true);
    }
}
