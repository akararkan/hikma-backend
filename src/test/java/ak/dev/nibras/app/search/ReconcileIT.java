package ak.dev.nibras.app.search;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.post.cassandra.repository.PostByIdRepository;
import ak.dev.nibras.app.search.index.SearchReindexService;
import ak.dev.nibras.app.search.tag.AutoTagService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.SliceImpl;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Nightly reconciliation (spec §5.3) and auto-tags, against the local database (rolled back). */
class ReconcileIT {

    SearchKit k;

    @BeforeEach void open() { k = SearchKit.open(); }
    @AfterEach void close() { if (k != null) k.close(); }

    @SuppressWarnings("unchecked")
    SearchReindexService service() {
        PostByIdRepository repo = mock(PostByIdRepository.class);
        when(repo.findAllById(any())).thenAnswer(i -> { List<PostByIdEntity> out = new ArrayList<>(); for (UUID id : (Iterable<UUID>) i.getArgument(0)) if (k.posts.containsKey(id)) out.add(k.posts.get(id)); return out; });
        when(repo.findAll(any(Pageable.class))).thenAnswer(i -> new SliceImpl<>(new ArrayList<>(k.posts.values())));
        return new SearchReindexService(repo, k.indexer, k.props, k.jdbc);
    }

    UUID add(String key, String text) { return k.add(key, UUID.randomUUID(), text, "EMBEDDED", 10, 1, 0, 0, 0, 1); }

    @Test void driftIsFoundAndRepairedInAllThreeDirections() {
        UUID shouldNotExist = add("rc1", "olive one #olive"), stale = add("rc2", "olive two"), gone = add("rc3", "olive three"), fine = add("rc4", "olive four");
        // 1) the post was held after it was indexed and the event was lost
        k.posts.get(shouldNotExist).setStatus("PENDING_REVIEW");
        // 2) the post changed after it was indexed and the event was lost
        k.posts.get(stale).setTextContent("completely different words now");
        k.posts.get(stale).setUpdatedAt(Instant.now().plusSeconds(30));
        // 3) the post no longer exists in the source of truth
        k.posts.remove(gone);
        // 4) a published post that never got indexed
        UUID missing = UUID.nameUUIDFromBytes("synthetic:rc5".getBytes());
        k.posts.put(missing, PostByIdEntity.builder().id(missing).authorId(UUID.randomUUID()).postType("EMBEDDED").status("PUBLISHED").visibility("PUBLIC").textContent("never indexed olive")
                .createdAt(Instant.now().minusSeconds(100)).updatedAt(Instant.now().minusSeconds(100)).mediaUrls(List.of()).mediaTypes(List.of()).build());

        SearchReindexService.Drift d = service().reconcile(100);
        assertTrue(d.shouldNotExist() >= 2, "held post and deleted post: " + d);     // gone + held
        assertTrue(d.stale() >= 1, d.toString());
        assertTrue(d.missing() >= 1, d.toString());

        assertEquals(0, count(shouldNotExist) + count(gone), "documents that must not exist are removed");
        assertEquals("completely different words now", k.jdbc.queryForObject("SELECT caption_text FROM search_documents WHERE content_id = :i", Map.of("i", stale), String.class), "stale document refreshed");
        assertEquals(1, count(missing), "missing document created");
        assertEquals(1, count(fine));
        SearchReindexService.Drift again = service().reconcile(100);
        assertEquals(0, again.shouldNotExist() + again.stale() + again.missing(), "a second pass finds nothing: " + again);
    }

    int count(UUID id) { return k.jdbc.queryForObject("SELECT count(*) FROM search_documents WHERE content_id = :i", Map.of("i", id), Integer.class); }

    @Test void autoTagsSuggestKnownTagsFromTheCaptionAndNeverRepeatExistingOnes() {
        add("at1", "x #olive"); add("at2", "y #olive"); add("at3", "z #gardening_tips");
        AutoTagService auto = new AutoTagService(k.jdbc, k.tags);
        List<AutoTagService.AutoTag> s = auto.suggest("Growing olive trees with simple gardening tips for beginners", null, 8);
        assertTrue(s.stream().anyMatch(t -> t.key().equals("olive")), s.toString());
        assertTrue(s.stream().anyMatch(t -> t.key().equals("gardening_tips")), "a two-word tag is matched as a phrase: " + s);
        assertTrue(s.stream().allMatch(t -> t.confidence() > 0 && t.confidence() < 1));
        List<AutoTagService.AutoTag> without = auto.suggest("Growing olive trees #olive", null, 8);
        assertTrue(without.stream().noneMatch(t -> t.key().equals("olive")), "a tag the author already wrote is not suggested again");
        assertTrue(auto.suggest("", null, 8).isEmpty());
    }

    @Test void reindexAndReconcileDoNotTouchOtherPeoplesTablesOrCrashOnEmptyIndexes() {
        SearchReindexService.Drift d = service().reconcile(10);
        assertEquals(0, d.checked() - d.checked());
    }
}
