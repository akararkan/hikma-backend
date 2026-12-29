package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.feed.social.EligibilityService;
import ak.dev.nibras.app.feed.social.RelationshipService;
import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The authoritative gate: it trusts the source of truth, never the index, and it fails closed. */
class VisibilityGateTest {

    final PostByIdRepository posts = mock(PostByIdRepository.class);
    final EligibilityService elig = mock(EligibilityService.class);
    final RelationshipService rel = mock(RelationshipService.class);
    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final VisibilityGate gate = new VisibilityGate(posts, elig, rel, jdbc, new SimpleMeterRegistry());
    final UUID viewer = UUID.randomUUID();

    PostByIdEntity post(UUID id, UUID author, String status, String vis) {
        return PostByIdEntity.builder().id(id).authorId(author).status(status).visibility(vis).build();
    }

    @SuppressWarnings("unchecked")
    void optedOut(UUID... authors) {
        when(jdbc.queryForList(anyString(), anyMap(), eq(UUID.class))).thenReturn(List.of(authors));
    }

    @Test void missingPostsAreDeniedBecauseTheIndexMayBeStale() {
        UUID gone = UUID.randomUUID();
        when(posts.findAllById(any())).thenReturn(List.of());
        optedOut();
        VisibilityGate.Verdict v = gate.check(viewer, List.of(gone));
        assertTrue(v.allowed().isEmpty());
        assertEquals("MISSING", v.denied().get(gone));
    }

    @Test void authorsWhoOptedOutAreDeniedBeforeEligibilityIsAsked() {
        UUID id = UUID.randomUUID(), author = UUID.randomUUID();
        when(posts.findAllById(any())).thenReturn(List.of(post(id, author, "PUBLISHED", "PUBLIC")));
        optedOut(author);
        when(elig.filterFor(viewer)).thenReturn(mock(EligibilityService.ViewerFilter.class));
        when(elig.eligiblePosts(any(), any(), any(), any())).thenReturn(Set.of(id));
        VisibilityGate.Verdict v = gate.check(viewer, List.of(id));
        assertTrue(v.allowed().isEmpty());
        assertEquals("AUTHOR_OPTED_OUT", v.denied().get(id));
    }

    @Test void eligibilityDecidesStatusAudienceBlocksAndMutes() {
        UUID ok = UUID.randomUUID(), held = UUID.randomUUID(), author = UUID.randomUUID();
        when(posts.findAllById(any())).thenReturn(List.of(post(ok, author, "PUBLISHED", "PUBLIC"), post(held, author, "PENDING_REVIEW", "PUBLIC")));
        optedOut();
        when(elig.filterFor(viewer)).thenReturn(mock(EligibilityService.ViewerFilter.class));
        when(elig.eligiblePosts(any(), any(), any(), any())).thenAnswer(i -> {
            Map<UUID, EligibilityService.Denial> why = i.getArgument(3);
            why.put(held, EligibilityService.Denial.NOT_PUBLISHED);
            return Set.of(ok);
        });
        VisibilityGate.Verdict v = gate.check(viewer, List.of(ok, held));
        assertEquals(List.of(ok), new ArrayList<>(v.allowed().keySet()));
        assertEquals("NOT_PUBLISHED", v.denied().get(held));
    }

    @Test void anonymousViewersSeeOnlyPublishedPublicPosts() {
        UUID pub = UUID.randomUUID(), followers = UUID.randomUUID(), held = UUID.randomUUID(), a = UUID.randomUUID();
        when(posts.findAllById(any())).thenReturn(List.of(post(pub, a, "PUBLISHED", "PUBLIC"), post(followers, a, "PUBLISHED", "FOLLOWERS_ONLY"), post(held, a, "PENDING_REVIEW", "PUBLIC")));
        optedOut();
        VisibilityGate.Verdict v = gate.check(null, List.of(pub, followers, held));
        assertEquals(List.of(pub), new ArrayList<>(v.allowed().keySet()));
        verifyNoInteractions(elig);
    }

    @Test void whenTheSourceOfTruthCannotBeReadTheGateThrowsSoTheCallerFailsClosed() {
        when(posts.findAllById(any())).thenThrow(new IllegalStateException("cassandra down"));
        assertThrows(IllegalStateException.class, () -> gate.check(viewer, List.of(UUID.randomUUID())));
    }

    @Test void nullStatusReadsAsPublishedForLegacyRows() {
        UUID id = UUID.randomUUID(), a = UUID.randomUUID();
        when(posts.findAllById(any())).thenReturn(List.of(post(id, a, null, null)));
        optedOut();
        assertEquals(1, gate.check(null, List.of(id)).allowed().size());
    }
}
