package ak.dev.nibras.app.feed.ranking;

import ak.dev.nibras.app.feed.social.EligibilityService.ViewerFilter;
import ak.dev.nibras.app.feed.store.ProfileLookup;
import ak.dev.nibras.app.post.cassandra.entity.CommentByPostEntity;
import ak.dev.nibras.app.post.cassandra.repository.CommentByPostRepository;
import ak.dev.nibras.app.post.cassandra.repository.CommentCounterRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Query-count regression (perf brief §5.3 / BACKEND_PERF.md): selecting featured comments for a PAGE of cards must
 * look the commenters' profiles and the comment counters up ONCE, not once per card.
 */
class FeaturedCommentBatchTest {

    @Test
    void pageOfCardsCostsOneProfileLookupAndOneCounterLookup() {
        CommentByPostRepository comments = mock(CommentByPostRepository.class);
        CommentCounterRepository counters = mock(CommentCounterRepository.class);
        ProfileLookup profiles = mock(ProfileLookup.class);
        when(profiles.bulk(anyCollection())).thenReturn(Map.of());
        when(counters.findAllById(any())).thenReturn(List.of());

        List<FeaturedCommentService.Request> reqs = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            UUID post = UUID.randomUUID();
            CommentByPostEntity c = CommentByPostEntity.builder().postId(post).commentId(UUID.randomUUID())
                    .authorId(UUID.randomUUID()).textContent("a thoughtful comment number " + i)
                    .createdAt(Instant.now()).deleted(false).build();
            when(comments.newestPage(eq(post), anyInt())).thenReturn(List.of(c));
            reqs.add(new FeaturedCommentService.Request(post, UUID.randomUUID(), Map.of()));
        }
        ViewerFilter filter = new ViewerFilter(UUID.randomUUID(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                Set.of(), Set.of(), Set.of());

        new FeaturedCommentService(comments, counters, profiles).selectAll(filter.viewer(), filter, reqs, "en");

        verify(profiles, times(1)).bulk(anyCollection());
        verify(counters, times(1)).findAllById(any());
        verify(comments, times(10)).newestPage(any(), anyInt());
    }

    @Test
    void emptyPageTouchesNothing() {
        ProfileLookup profiles = mock(ProfileLookup.class);
        var svc = new FeaturedCommentService(mock(CommentByPostRepository.class), mock(CommentCounterRepository.class), profiles);
        assertTrue(svc.selectAll(UUID.randomUUID(), null, List.of(), "en").isEmpty());
        verifyNoInteractions(profiles);
    }
}
