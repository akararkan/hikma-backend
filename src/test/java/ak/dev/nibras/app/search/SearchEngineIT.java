package ak.dev.nibras.app.search;

import ak.dev.nibras.app.post.cassandra.entity.PostByIdEntity;
import ak.dev.nibras.app.search.index.SearchEngine;
import ak.dev.nibras.app.search.index.SearchIndexer;
import ak.dev.nibras.app.search.tag.TagAdminService;
import ak.dev.nibras.app.search.tag.TagService;
import ak.dev.nibras.app.search.text.TextNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Tags, documents and the PostgreSQL engine against the local database (rolled back). */
class SearchEngineIT {

    SearchKit k;

    @BeforeEach void open() { k = SearchKit.open(); }
    @AfterEach void close() { if (k != null) k.close(); }

    UUID author() { return UUID.randomUUID(); }

    UUID post(String key, String text) { return k.add(key, author(), text, "EMBEDDED", 100, 5, 1, 1, 1, 1); }

    void edit(UUID id, String text) {
        PostByIdEntity p = k.posts.get(id);
        p.setTextContent(text);
        p.setUpdatedAt(Instant.now().plusSeconds(5));
        k.indexer.indexPost(id, false);
    }

    // ── tags ────────────────────────────────────────────────────────────────────

    @Test void tagsAreAssignedInAuthorOrderAndReplacedOnEdit() {
        UUID id = post("t1", "Baking at home #Bread #Baking #خبز");
        assertEquals(List.of("bread", "baking", "خبز"), k.tags.tagsOf("POST", id).stream().map(TagService.Assigned::key).toList());
        edit(id, "Baking at home #Pastry");
        assertEquals(List.of("pastry"), k.tags.tagsOf("POST", id).stream().map(TagService.Assigned::key).toList(), "the old tags leave nothing behind");
    }

    @Test void arabicAndKurdishTagsAreExtractedThatTheLegacyPatternMissed() {
        UUID id = post("t2", "طريقة #الخبز و #ڕێکەوت و #Çiya");
        assertEquals(Set.of("الخبز", "ڕێکەوت", "çiya"), new HashSet<>(k.tags.tagsOf("POST", id).stream().map(TagService.Assigned::key).toList()));
    }

    @Test void joinedFormAutoAliasAndReverseProposal() {
        post("t3", "first #mytag");
        UUID second = post("t4", "second #my_tag");
        TagService.TagRow primary = k.tags.byCanonical("mytag").orElseThrow();
        assertEquals(primary.id(), k.tags.tagsOf("POST", second).get(0).tagId(), "my_tag resolves to the established mytag");
        assertTrue(k.tags.byCanonical("my_tag").isEmpty(), "no duplicate tag was created");
        Boolean approved = k.jdbc.queryForObject("SELECT approved FROM tag_aliases WHERE alias_key = 'my_tag'", Map.of(), Boolean.class);
        assertTrue(approved, "joined-form rule applies automatically");

        // the reverse order only PROPOSES an alias: a person reviews it
        post("t5", "x #solo_tag");
        post("t6", "y #solotag");
        Boolean pending = k.jdbc.queryForObject("SELECT approved FROM tag_aliases WHERE alias_key = 'solotag'", Map.of(), Boolean.class);
        assertFalse(pending, "never merged on similarity alone");
    }

    @Test void bannedTagsAreMatchedOnLooseKeysSoSpellingTricksFail() {
        UUID first = post("b1", "x #ڕێکەوت");
        long id = k.tags.tagsOf("POST", first).get(0).tagId();
        TagAdminService admin = new TagAdminService(k.jdbc, k.tags, mock(ak.dev.nibras.app.search.index.SearchSync.class), new ObjectMapper());
        admin.setStatus(id, "BANNED", UUID.randomUUID(), "test");
        assertTrue(k.tags.isBanned(TextNormalizer.tagKeys("ڕێکەوت")));
        assertTrue(k.tags.isBanned(TextNormalizer.tagKeys("ريكهوت")), "Arabic-keyboard spelling of a banned Sorani tag");
        assertTrue(k.tags.isBanned(TextNormalizer.tagKeys("ڕێکە‌وت")), "with ZWNJ");
        UUID second = post("b2", "y #ريكهوت #fine");
        assertEquals(List.of("fine"), k.tags.tagsOf("POST", second).stream().map(TagService.Assigned::key).toList());
        assertTrue(k.tags.tagsOf("POST", first).isEmpty(), "existing uses of a banned tag are removed (policy DROP)");
        assertEquals(0, k.tags.suggest("ڕێک", 5).size(), "a banned tag is never suggested");
    }

    @Test void mergeRepointsContentKeepsOldKeysAsAliasesAndReindexes() {
        UUID a = post("m1", "x #colour"), b = post("m2", "y #color");
        long colour = k.tags.byCanonical("colour").orElseThrow().id(), color = k.tags.byCanonical("color").orElseThrow().id();
        ak.dev.nibras.app.search.index.SearchSync sync = mock(ak.dev.nibras.app.search.index.SearchSync.class);
        TagAdminService admin = new TagAdminService(k.jdbc, k.tags, sync, new ObjectMapper());
        int n = admin.merge(colour, color, UUID.randomUUID(), "same word");
        assertEquals(1, n);
        assertEquals(color, k.tags.tagsOf("POST", a).get(0).tagId());
        assertEquals(color, k.tags.resolveKey("colour").orElseThrow().id(), "the old spelling still resolves, through an approved alias");
        assertEquals(1, k.jdbc.queryForObject("SELECT count(*) FROM tag_admin_audit WHERE tag_id = :t AND action = 'MERGE'", Map.of("t", colour), Integer.class));
        org.mockito.Mockito.verify(sync).contentChanged(a, "TAG_MERGED");
    }

    @Test void aliasesAreAppliedOnlyWhenApproved() {
        UUID id = post("al1", "stuff #olive");
        long olive = k.tags.byCanonical("olive").orElseThrow().id();
        k.jdbc.update("INSERT INTO tag_aliases (alias_key, tag_id, alias_kind, approved, proposed_by) VALUES (:a, :t, 'TRANSLATION', false, 'SYSTEM')", Map.of("t", olive, "a", TextNormalizer.tagKeys("زيتون").canonical()));
        assertTrue(k.tags.resolveKey("زيتون").isEmpty(), "a proposed alias does nothing");
        k.jdbc.update("UPDATE tag_aliases SET approved = true WHERE alias_key = :a", Map.of("a", TextNormalizer.tagKeys("زيتون").canonical()));
        assertEquals(olive, k.tags.resolveKey("#زيتون").orElseThrow().id());
        assertNotNull(id);
    }

    @Test void tagCountsCountOnlyApprovedVisibleItems() {
        UUID a = post("c1", "x #counted"), b = post("c2", "y #counted");
        long tag = k.tags.byCanonical("counted").orElseThrow().id();
        assertEquals(2, k.tags.postCount(tag));
        k.posts.get(b).setStatus("PENDING_REVIEW");                       // held by moderation
        k.indexer.indexPost(b, false);
        assertEquals(1, k.tags.postCount(tag), "a held post does not raise the total");
        k.posts.get(a).setStatus("DELETED");
        k.indexer.indexPost(a, false);
        assertEquals(0, k.tags.postCount(tag));
    }

    @Test void relatedTagsUsePmiWithMinimumSupport() {
        for (int i = 0; i < 4; i++) post("r" + i, "x #olive #gardening");
        for (int i = 4; i < 12; i++) post("r" + i, "y #olive #news");
        for (int i = 12; i < 40; i++) post("r" + i, "z #news");
        long olive = k.tags.byCanonical("olive").orElseThrow().id();
        List<TagService.Related> rel = k.tags.related(olive, 5);
        assertFalse(rel.isEmpty());
        assertEquals("gardening", rel.get(0).tag().canonicalKey(), "specific co-occurrence beats the generic tag everyone uses");
        assertTrue(rel.stream().allMatch(r -> r.cooccurrence() >= 3));
    }

    // ── what may be indexed ─────────────────────────────────────────────────────

    @Test void onlyApprovedVisibleContentIsIndexed() {
        UUID ok = post("i1", "approved post about olives #olive");
        assertEquals(1, k.engine.documentCount());
        for (String status : List.of("PENDING_REVIEW", "REJECTED", "REMOVED", "DELETED")) {
            k.posts.get(ok).setStatus(status);
            assertEquals(SearchIndexer.Outcome.REMOVED, k.indexer.indexPost(ok, false), status);
            assertEquals(0, k.engine.documentCount(), status);
            k.posts.get(ok).setStatus("PUBLISHED");
            k.indexer.indexPost(ok, true);
            assertEquals(1, k.engine.documentCount());
        }
        k.posts.get(ok).setVisibility("ONLY_ME");
        k.indexer.indexPost(ok, false);
        assertEquals(0, k.engine.documentCount(), "private content is never indexed");
        k.posts.get(ok).setVisibility("FOLLOWERS_ONLY");
        k.indexer.indexPost(ok, false);
        assertEquals(0, k.engine.documentCount(), "followers-only is off by default (owner decision)");
        k.props.getIndex().setIndexFollowersOnly(true);
        k.indexer.indexPost(ok, true);
        assertEquals(1, k.engine.documentCount());
        k.props.getIndex().setIndexFollowersOnly(false);
    }

    @Test void postsFromOptedOutAuthorsAreNotIndexed() {
        UUID author = author();
        k.jdbc.update("INSERT INTO user_search_settings (user_id, hidden_from_search) VALUES (:u, true)", Map.of("u", author));
        UUID id = k.add("o1", author, "hello world", "EMBEDDED", 1, 0, 0, 0, 0, 1);
        assertEquals(0, k.engine.documentCount());
        assertNotNull(id);
    }

    @Test void storiesAndBareRepostsAreNotSearchable() {
        UUID story = k.add("s1", author(), "a story", "STORY", 1, 0, 0, 0, 0, 1);
        UUID repost = k.add("s2", author(), "", "REPOST", 1, 0, 0, 0, 0, 1);
        assertEquals(0, k.engine.documentCount());
        assertNotNull(story); assertNotNull(repost);
    }

    @Test void olderEventsNeverOverwriteNewerDocuments() {
        UUID id = post("v1", "first version about olive");
        PostByIdEntity p = k.posts.get(id);
        long v = k.jdbc.queryForObject("SELECT version FROM search_documents WHERE content_id = :i", Map.of("i", id), Long.class);
        k.engine.upsert(new SearchEngine.IndexDocument("POST", id, p.getAuthorId(), v - 10_000, "TEXT", "en", 0.9, "STALE caption", "", "", "", "", "", "", "", "stale caption", "stale caption", "", "", "", "",
                "PUBLIC", Instant.now(), null, null, 0.5, 0, "", null, Map.of()));
        String caption = k.jdbc.queryForObject("SELECT caption_text FROM search_documents WHERE content_id = :i", Map.of("i", id), String.class);
        assertEquals("first version about olive", caption);
    }

    @Test void reindexingTheSameStateIsIdempotent() {
        UUID id = post("v2", "steady text #steady");
        for (int i = 0; i < 5; i++) k.indexer.indexPost(id, false);
        assertEquals(1, k.engine.documentCount());
        assertEquals(1, k.tags.tagsOf("POST", id).size());
        assertEquals(1, k.jdbc.queryForObject("SELECT df FROM search_vocab WHERE term = 'steady'", Map.of(), Integer.class), "vocabulary counts a document once");
    }

    // ── retrieval stages ────────────────────────────────────────────────────────

    SearchEngine.EngineQuery q(SearchEngine.Stage stage, List<String> strict, List<String> fuzzy) {
        return new SearchEngine.EngineQuery(stage, strict, strict.stream().map(TextNormalizer::looseOfStrict).toList(), List.of(), List.of(), Set.of(), fuzzy, Set.of(), Set.of(), null, null, null, 50);
    }

    @Test void strictAndLooseMatchingAndStrictWins() {
        UUID arabicKeyboard = post("l1", "قهلای کون");          // typed without ە ڵ ۆ
        UUID proper = post("l2", "قەڵای کۆن");
        List<SearchEngine.Candidate> c = k.engine.searchCandidates(q(SearchEngine.Stage.STRICT_AND, TextNormalizer.strictTokens("قەڵای کۆن"), List.of()));
        assertEquals(2, c.size(), "both spellings are found");
        SearchEngine.Candidate first = c.get(0);
        assertEquals(proper, first.contentId(), "the strict match ranks first");
        assertTrue(first.strictRank() > 0);
        SearchEngine.Candidate other = c.stream().filter(x -> x.contentId().equals(arabicKeyboard)).findFirst().orElseThrow();
        assertEquals(0, other.strictRank(), 1e-9);
        assertTrue(other.looseRank() > 0);
    }

    @Test void orStageRelaxesAndFuzzyFindsMisspellings() {
        post("f1", "landscape photography at sunrise");
        assertTrue(k.engine.searchCandidates(q(SearchEngine.Stage.STRICT_AND, List.of("photography", "sunset"), List.of())).isEmpty());
        assertEquals(1, k.engine.searchCandidates(q(SearchEngine.Stage.OR, List.of("photography", "sunset"), List.of())).size());
        List<String> similar = k.engine.similarTerms("photografy", 3, 0.3);
        assertTrue(similar.contains("photography"), similar.toString());
        assertEquals(1, k.engine.searchCandidates(q(SearchEngine.Stage.FUZZY, List.of("photografy"), similar)).size());
    }

    @Test void exclusionsAndPhrases() {
        post("p1", "old citadel history");
        post("p2", "old history of a citadel");
        SearchEngine.EngineQuery phrase = new SearchEngine.EngineQuery(SearchEngine.Stage.STRICT_AND, List.of(), List.of(), List.of("old citadel"), List.of(), Set.of(), List.of(), Set.of(), Set.of(), null, null, null, 10);
        assertEquals(1, k.engine.searchCandidates(phrase).size(), "a quoted phrase must appear as written");
        SearchEngine.EngineQuery excl = new SearchEngine.EngineQuery(SearchEngine.Stage.STRICT_AND, List.of("history"), List.of("history"), List.of(), List.of("citadel"), Set.of(), List.of(), Set.of(), Set.of(), null, null, null, 10);
        assertEquals(0, k.engine.searchCandidates(excl).size() - 0 - 0, "both mention a citadel");
    }

    @Test void enrichedLayersAreIndexedOnlyWhenTheyPassedTheirGate() {
        UUID id = post("e1", "a quiet clip");
        k.enrichment.save("POST", id, "OCR", "DONE", "welcome to the harbour festival", 0.9, "en", null, true);
        k.enrichment.save("POST", id, "ASR", "SKIPPED_LOW_QUALITY", null, 0, null, "LOW_CONFIDENCE", true);
        k.posts.get(id).setUpdatedAt(Instant.now().plusSeconds(10));
        k.indexer.indexPost(id, true);
        assertEquals(1, k.engine.searchCandidates(q(SearchEngine.Stage.STRICT_AND, List.of("harbour", "festival"), List.of())).size(), "on-screen text is searchable");
        String asr = k.jdbc.queryForObject("SELECT COALESCE(asr_text, '') FROM search_documents WHERE content_id = :i", Map.of("i", id), String.class);
        assertEquals("", asr, "a transcript below the quality gate is never indexed");
        String state = k.jdbc.queryForObject("SELECT enrichment_state::text FROM search_documents WHERE content_id = :i", Map.of("i", id), String.class);
        assertTrue(state.contains("SKIPPED_LOW_QUALITY") && state.contains("DONE"), state);
    }

    @Test void enrichmentFailureLeavesCaptionAndTagSearchWorking() {
        UUID id = post("e2", "olive harvest #olive");
        k.enrichment.save("POST", id, "OCR", "FAILED", null, 0, null, "boom", true);
        k.indexer.indexPost(id, true);
        assertEquals(1, k.engine.searchCandidates(q(SearchEngine.Stage.STRICT_AND, List.of("olive"), List.of())).size());
    }

    @Test void healthReportsTrigramAndCounts() {
        post("h1", "x #y1");
        SearchEngine.Health h = k.engine.health();
        assertTrue(h.up());
        assertTrue(h.trigramAvailable());
        assertTrue(h.documents() >= 1);
    }
}
