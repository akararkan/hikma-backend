package ak.dev.nibras.app.post.dto;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.*;
import ak.dev.nibras.app.post.cassandra.service.PostHydrator;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Media viewer brief (2026-12-26): every post media item says whether it may open full screen. Invented data only. */
class PostMediaStatusTest {

    @AfterEach
    void signOut() { SecurityContextHolder.clearContext(); }

    @ParameterizedTest(name = "post {0}, asset hidden {1}, url {2} -> {3}")
    @CsvSource(nullValues = "null", value = {
            "PUBLISHED, false, /m/a.jpg, approved",
            "null, false, /m/a.jpg, approved",
            "published, false, /m/a.jpg, approved",
            "PUBLISHED, true, null, pending",       // quarantined asset: no address handed out
            "PUBLISHED, false, null, pending",      // nothing to open
            "PUBLISHED, false, ' ', pending",
            "PENDING_REVIEW, false, /m/a.jpg, pending",
            "HELD, false, /m/a.jpg, pending",
            "REMOVED, false, /m/a.jpg, rejected",
            "REJECTED, false, /m/a.jpg, rejected",
            "DELETED, false, /m/a.jpg, rejected",
    })
    void statusRule(String postStatus, boolean hidden, String url, String expected) {
        assertThat(PostMediaDto.statusOf(postStatus, hidden, url)).isEqualTo(expected);
    }

    @Test
    void theOldConstructorLeavesTheStatusOutSoClientsFailClosed() {
        PostMediaDto d = new PostMediaDto("/m/1.jpg", "IMAGE", null, null, null, null, 1080, 1350, null,
                null, null, null, null, null, null, null, null, null);
        assertThat(d.status()).isNull();
    }

    @Test
    void feedItemsCarryAStatusOnEveryItem() {
        UUID author = UUID.randomUUID();
        PostByIdEntity live = post(author, "PUBLISHED"), held = post(author, "PENDING_REVIEW");
        PostByIdRepository byId = mock(PostByIdRepository.class);
        UserRepository users = mock(UserRepository.class);
        when(byId.findAllById(anySet())).thenReturn(List.of(live, held));
        when(users.findAllById(anySet())).thenReturn(List.of());
        PostHydrator h = new PostHydrator(users, mock(ak.dev.nibras.app.knowledge.service.KnowledgeVocabularyService.class),
                mock(ak.dev.nibras.app.media.service.MediaVariantHydrator.class), byId, mock(PostCounterRepository.class),
                mock(CommentCounterRepository.class), mock(ReactionByPostRepository.class),
                mock(CommentReactionRepository.class), mock(SaveLookupRepository.class));
        // the author sees their own held post; its media is not openable yet
        User u = User.builder().id(author).username("a").fname("A").lname("B").email("a@test.local").build();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(u, null, List.of()));
        PostResponse liveOut = h.hydrate(live);
        assertThat(liveOut.media()).extracting(PostMediaDto::status).containsExactly("approved", "approved");
        assertThat(liveOut.media()).extracting(PostMediaDto::type).containsExactly("IMAGE", "VIDEO");
        PostResponse heldOut = h.hydrate(held);
        assertThat(heldOut.media()).extracting(PostMediaDto::status).containsExactly("pending", "pending");
    }

    static PostByIdEntity post(UUID author, String status) {
        PostByIdEntity p = new PostByIdEntity();
        p.setId(UUID.randomUUID()); p.setAuthorId(author); p.setStatus(status); p.setVisibility("PUBLIC");
        p.setPostType("POST"); p.setTextContent("hello"); p.setCreatedAt(Instant.now());
        p.setMediaUrls(List.of("/m/a.jpg", "/m/b.mp4"));
        p.setMediaTypes(List.of("IMAGE", "VIDEO"));
        return p;
    }
}
