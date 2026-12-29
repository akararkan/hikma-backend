package ak.dev.nibras.app.search;

import ak.dev.nibras.app.search.api.QueryLogService;
import ak.dev.nibras.app.search.api.SearchDtos.*;
import ak.dev.nibras.app.search.api.SearchService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;

/** The whole search service against PostgreSQL (rolled back): visibility, paging, degradation, privacy, suggestions, trending. */
class SearchPipelineIT {

    SearchKit k;

    @BeforeEach void open() { k = SearchKit.open(); }
    @AfterEach void close() { if (k != null) k.close(); }

    UUID olive(String key, String extra) { return k.add(key, UUID.randomUUID(), "olive trees in the garden " + extra, "EMBEDDED", 300, 10, 2, 1, 1, 2); }

    // ── the double gate ─────────────────────────────────────────────────────────

    @Test void deniedAndStaleItemsNeverLeaveTheApi() {
        UUID shown = olive("g1", "#olive"), deniedByGate = olive("g2", "#olive"), heldNow = olive("g3", "#olive"), gone = olive("g4", "#olive");
        k.denied.add(deniedByGate);                       // e.g. the viewer blocked the author since the index was written
        k.posts.get(heldNow).setStatus("PENDING_REVIEW"); // moderation held it; the index has not caught up
        k.denied.add(heldNow);
        k.posts.remove(gone);                              // deleted in the source of truth, still in the index
        SearchResponse r = k.search.search(UUID.randomUUID(), k.req("olive trees"));
        assertEquals(List.of(shown), k.ids(r));
    }

    @Test void theGateIsRecheckedOnEveryPageNotOnlyAtTheStart() {
        List<UUID> all = new ArrayList<>();
        for (int i = 0; i < 30; i++) all.add(k.add("pg" + i, UUID.randomUUID(), "harbour festival number " + i, "EMBEDDED", 100 + i, 5, 1, 1, 1, 1));
        SearchService.Request first = new SearchService.Request("harbour festival", "all", null, null, null, null, 10, false);
        SearchResponse p1 = k.search.search(null, first);
        List<UUID> page1 = k.ids(p1);
        assertEquals(10, page1.size());
        assertNotNull(p1.nextCursor());
        // an item that would be on page 2 becomes hidden between the requests
        SearchResponse peek = k.search.search(null, new SearchService.Request("harbour festival", "all", null, null, null, p1.nextCursor(), 10, false));
        UUID willHide = k.ids(peek).get(0);
        k.denied.add(willHide);
        SearchResponse p2 = k.search.search(null, new SearchService.Request("harbour festival", "all", null, null, null, p1.nextCursor(), 10, false));
        assertFalse(k.ids(p2).contains(willHide), "hidden after page 1 was served, absent from page 2");
        assertTrue(Collections.disjoint(page1, k.ids(p2)), "no duplicates across pages");
    }

    @Test void whenTheGateFailsTheAnswerIsEmptyNeverUnchecked() {
        olive("gf1", "#olive");
        Mockito.doThrow(new IllegalStateException("cassandra down")).when(k.gate).check(any(), any());
        SearchResponse r = k.search.search(UUID.randomUUID(), k.req("olive"));
        assertTrue(k.ids(r).isEmpty());
        assertTrue(r.meta().degraded());
        assertTrue(r.meta().degradedStages().contains("visibility-gate"));
    }

    @Test void authorsWhoOptedOutOfSearchAreCutInSqlToo() {
        UUID hidden = UUID.randomUUID();
        k.jdbc.update("INSERT INTO user_search_settings (user_id, hidden_from_search) VALUES (:u, true)", Map.of("u", hidden));
        k.indexer.indexPost(k.add("oo1", UUID.randomUUID(), "olive trees visible", "EMBEDDED", 10, 1, 0, 0, 0, 1), false);
        UUID id = UUID.nameUUIDFromBytes("synthetic:oo2".getBytes());
        k.add("oo2", hidden, "olive trees hidden author", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        // the indexer refuses to index them; even if a stale row existed the engine query excludes them
        assertEquals(0, k.jdbc.queryForObject("SELECT count(*) FROM search_documents WHERE content_id = :i", Map.of("i", id), Integer.class));
        assertEquals(1, k.ids(k.search.search(null, k.req("olive trees"))).size());
    }

    // ── query handling ──────────────────────────────────────────────────────────

    @Test void tagOperatorFindsByTagAndShowsATagCard() {
        UUID id = k.add("tc1", UUID.randomUUID(), "plain words only #olive", "EMBEDDED", 100, 5, 1, 1, 1, 1);
        k.add("tc2", UUID.randomUUID(), "nothing to do with it", "EMBEDDED", 100, 5, 1, 1, 1, 1);
        SearchResponse r = k.search.search(null, k.req("#olive"));
        assertEquals("TAG", r.query().intent());
        assertEquals(List.of(id), k.ids(r));
        assertEquals("TAG_CARD", r.sections().get(0).type());
        assertEquals("olive", r.sections().get(0).tag().key());
        assertEquals(1, r.sections().get(0).tag().postCount());
    }

    @Test void bannedAndHiddenTagsAreNotSearchableAsTags() {
        k.add("bt1", UUID.randomUUID(), "text #secret", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        k.jdbc.update("UPDATE tags SET status = 'BANNED' WHERE canonical_key = 'secret'", Map.of());
        k.tags.invalidateBanned();
        SearchResponse r = k.search.search(null, k.req("#secret"));
        assertTrue(r.sections().stream().noneMatch(s -> "TAG_CARD".equals(s.type())));
        assertEquals(0, r.meta().resultCount());
    }

    @Test void restrictedTagsAreFoundByExactMatchOnlyAndNeverPromoted() {
        k.add("rt1", UUID.randomUUID(), "text #restricted_tag", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        k.jdbc.update("UPDATE tags SET status = 'RESTRICTED' WHERE canonical_key = 'restricted_tag'", Map.of());
        assertEquals(1, k.ids(k.search.search(null, k.req("#restricted_tag"))).size(), "exact match works");
        assertTrue(k.tags.suggest("restricted", 5).isEmpty(), "never suggested");
        k.jdbc.update("DELETE FROM suggestion_terms", Map.of());
    }

    @Test void misspellingGetsCorrectedOnlyWhenTheOriginalFindsAlmostNothing() {
        k.add("sp1", UUID.randomUUID(), "landscape photography at sunrise", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        SearchResponse r = k.search.search(null, k.req("photografy"));
        assertEquals("photografy", r.query().correctedFrom());
        assertEquals("photography", r.query().normalized());
        assertEquals(1, k.ids(r).size());
        SearchResponse exact = k.search.search(null, k.req("photography"));
        assertNull(exact.query().correctedFrom(), "a correct word is never rewritten");
        SearchResponse handle = k.search.search(null, k.req("@photografy"));
        assertNull(handle.query().correctedFrom(), "handles are never corrected");
    }

    @Test void zeroResultsAlwaysOfferSomethingToTry() {
        k.add("z1", UUID.randomUUID(), "history of the citadel #history", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        SearchResponse r = k.search.search(null, k.req("histry"));
        assertFalse(r.relatedTags().isEmpty() && r.meta().resultCount() == 0, "an empty page is never a dead end");
        SearchResponse none = k.search.search(null, k.req("qqqqzzzz"));
        assertEquals(0, none.meta().resultCount());
        assertNotNull(none.relatedSearches());
    }

    @Test void phraseAndExcludeOperators() {
        UUID a = k.add("ph1", UUID.randomUUID(), "old citadel history and walls", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        k.add("ph2", UUID.randomUUID(), "history of an old market", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        assertEquals(List.of(a), k.ids(k.search.search(null, k.req("\"old citadel\""))));
        assertEquals(List.of(a), k.ids(k.search.search(null, k.req("history -market"))));
    }

    @Test void typeFiltersReelsPostsPeopleTags() {
        UUID reel = k.add("ty1", UUID.randomUUID(), "olive reel", "REEL", 10, 1, 0, 0, 0, 1);
        UUID post = k.add("ty2", UUID.randomUUID(), "olive post", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        assertEquals(List.of(reel), k.ids(k.search.search(null, new SearchService.Request("olive", "reels", null, null, null, null, 20, false))));
        assertEquals(List.of(post), k.ids(k.search.search(null, new SearchService.Request("olive", "posts", null, null, null, null, 20, false))));
        assertThrows(ak.dev.nibras.app.common.exception.AppException.class, () -> k.search.search(null, new SearchService.Request("olive", "places", null, null, null, null, 20, false)));
        assertThrows(ak.dev.nibras.app.common.exception.AppException.class, () -> k.search.search(null, k.req("   ")));
    }

    @Test void timeFilterAndNewestSort() {
        UUID old = k.add("tf1", UUID.randomUUID(), "olive grove", "EMBEDDED", 5000, 500, 100, 50, 80, 40);
        UUID fresh = k.add("tf2", UUID.randomUUID(), "olive grove", "EMBEDDED", 10, 0, 0, 0, 0, 0);
        assertEquals(List.of(fresh), k.ids(k.search.search(null, new SearchService.Request("olive", "all", "7d", null, null, null, 20, false))));
        List<UUID> newest = k.ids(k.search.search(null, new SearchService.Request("olive", "all", null, null, "newest", null, 20, false)));
        assertEquals(List.of(fresh, old), newest);
    }

    @Test void sensitiveQueriesShowASupportCardAndStricterFilters() {
        k.jdbc.update("INSERT INTO search_sensitive_terms (term_key, support_key) VALUES ('testsensitive', 'support.test')", Map.of());
        k.add("se1", UUID.randomUUID(), "testsensitive article", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        SearchResponse r = k.search.search(null, k.req("testsensitive"));
        assertNotNull(r.supportCard());
        assertEquals("support.test", r.supportCard().key());
        assertNull(k.search.search(null, k.req("olive")).supportCard(), "the list is empty by default: no card for ordinary queries");
    }

    @Test void viralIrrelevantContentIsNotEligible() {
        UUID viral = k.add("v1", UUID.randomUUID(), "giveaway follow and win now #giveaway", "EMBEDDED", 2_000_000, 600_000, 200_000, 150_000, 150_000, 1);
        UUID real = k.add("v2", UUID.randomUUID(), "baking bread at home", "EMBEDDED", 100, 1, 0, 0, 0, 20);
        List<UUID> ids = k.ids(k.search.search(null, k.req("bread")));
        assertEquals(List.of(real), ids);
        assertFalse(ids.contains(viral));
    }

    @Test void spamStuffedPostRanksBelowAnHonestOne() {
        UUID honest = k.add("sp-h", UUID.randomUUID(), "olive trees need watering and pruning #olive #gardening", "EMBEDDED", 200, 8, 2, 1, 1, 5);
        UUID stuffed = k.add("sp-s", UUID.randomUUID(), "olive olive olive olive olive olive #olive #fyp #viral #trending #follow4follow #giveaway #foryou #boost", "EMBEDDED", 200, 8, 2, 1, 1, 5);
        List<UUID> ids = k.ids(k.search.search(null, new SearchService.Request("olive", "all", null, null, null, null, 20, true)));
        assertEquals(honest, ids.get(0));
        assertTrue(ids.contains(stuffed), "demoted, not deleted: demotion is bounded and explainable");
        SearchResponse explained = k.search.search(null, new SearchService.Request("olive", "all", null, null, null, null, 20, true));
        ContentItem s = explained.sections().stream().filter(x -> "CONTENT".equals(x.type())).findFirst().orElseThrow().items().stream().filter(i -> i.id().equals(stuffed)).findFirst().orElseThrow();
        assertTrue((Double) s.explain().get("spamPenalty") > 0);
    }

    @Test void highlightsAndMatchedOnAreReturned() {
        k.add("hl1", UUID.randomUUID(), "Çiya û ڕێکەوت olive harvest #olive", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        ContentItem item = k.search.search(null, k.req("harvest")).sections().stream().filter(s -> "CONTENT".equals(s.type())).findFirst().orElseThrow().items().get(0);
        assertTrue(item.matchedOn().contains("caption"));
        assertEquals("caption", item.highlights().get(0).field());
        int[] r = item.highlights().get(0).ranges().get(0);
        assertEquals("harvest", item.caption().substring(r[0], r[1]));
        assertTrue(item.tags().contains("olive"));
    }

    // ── people ──────────────────────────────────────────────────────────────────

    @Test void peopleAreFoundByHandleAndNameWithTheSameNormalizer() {
        UUID u = UUID.randomUUID();
        k.jdbc.update("INSERT INTO search_people (user_id, username, display_name, handle_key, name_strict, name_loose, searchable) VALUES (:u, 'rebaz.k', 'ڕێباز کەریم', 'rebaz.k', 'ڕێباز کەریم', 'ریباز کهریم', true)", Map.of("u", u));
        SearchResponse byHandle = k.search.search(null, new SearchService.Request("@rebaz.k", "people", null, null, null, null, 5, false));
        assertEquals(1, byHandle.sections().get(0).people().size());
        SearchResponse byArabicKeyboardName = k.search.search(null, new SearchService.Request("ريباز كهريم", "people", null, null, null, null, 5, false));
        assertEquals(u, byArabicKeyboardName.sections().get(0).people().get(0).id());
    }

    // ── privacy of the query data ───────────────────────────────────────────────

    @Test void theQueryLogNeverStoresTheRawUserIdAndHashesRotateWithTheSecret() {
        UUID user = UUID.randomUUID();
        k.search.search(user, k.req("olive harvest"));
        List<Map<String, Object>> rows = k.jdbc.queryForList("SELECT user_hash, query_norm FROM search_query_log WHERE query_norm = 'olive harvest'", Map.of());
        assertEquals(1, rows.size());
        String hash = (String) rows.get(0).get("user_hash");
        assertNotNull(hash);
        assertFalse(hash.contains(user.toString().substring(0, 8)));
        // a different secret (= a rotation) produces a different hash for the same user
        SearchProperties other = new SearchProperties();
        other.getPrivacy().setHashSecret("rotated-secret");
        QueryLogService rotated = new QueryLogService(k.jdbc, other);
        rotated.log(user, ak.dev.nibras.app.search.text.QueryAnalyzer.analyze("olive harvest"), 1, false);
        List<String> hashes = k.jdbc.queryForList("SELECT DISTINCT user_hash FROM search_query_log WHERE query_norm = 'olive harvest'", Map.of(), String.class);
        assertEquals(2, hashes.size(), "the same person is a different pseudonym after a rotation");
    }

    @Test void historyCanBeViewedClearedAndSwitchedOff() {
        UUID user = UUID.randomUUID();
        k.add("hi1", UUID.randomUUID(), "olive harvest", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        k.search.search(user, k.req("olive harvest"));
        k.search.search(user, k.req("harvest"));
        assertEquals(2, k.logs.history(user, 10).size());
        assertEquals(1, k.logs.clearHistory(user) - 1);
        assertTrue(k.logs.history(user, 10).isEmpty());
        k.search.search(user, k.req("olive harvest"));
        k.logs.saveSettings(user, false, null, null);
        assertTrue(k.logs.history(user, 10).isEmpty(), "switching history off deletes what exists");
        k.search.search(user, k.req("olive harvest"));
        assertTrue(k.logs.history(user, 10).isEmpty(), "and nothing new is kept");
        assertNull(k.jdbc.queryForObject("SELECT user_hash FROM search_query_log ORDER BY id DESC LIMIT 1", Map.of(), String.class), "no pseudonym is attached while history is off");
    }

    @Test void optingOutOfSearchRemovesTheAuthorsDocumentsImmediately() {
        UUID author = UUID.randomUUID();
        k.add("oi1", author, "olive trees visible until opt out", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        assertEquals(1, k.ids(k.search.search(null, k.req("olive trees"))).size());
        k.logs.saveSettings(author, null, null, true);
        assertEquals(0, k.ids(k.search.search(null, k.req("olive trees"))).size());
        assertEquals(0, k.jdbc.queryForObject("SELECT count(*) FROM search_documents WHERE author_id = :a", Map.of("a", author), Integer.class));
    }

    @Test void personalizationOffIsRespected() {
        UUID user = UUID.randomUUID();
        k.logs.saveSettings(user, null, false, null);
        assertFalse(k.logs.settingsOf(user).personalizationEnabled());
        k.add("pz1", UUID.randomUUID(), "olive harvest", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        SearchResponse r = k.search.search(user, new SearchService.Request("olive", "all", null, null, null, null, 20, true));
        ContentItem it = r.sections().stream().filter(s -> "CONTENT".equals(s.type())).findFirst().orElseThrow().items().get(0);
        assertEquals(0.0, ((Map<String, Double>) it.explain().get("parts")).get("personal"));
    }

    @Test void retentionJobDeletesOldRawLogsButKeepsRecentOnes() {
        k.jdbc.update("INSERT INTO search_query_log (user_hash, query_norm, created_at) VALUES ('h', 'old query', :t), ('h', 'new query', now())", Map.of("t", Timestamp.from(Instant.now().minus(Duration.ofDays(120)))));
        Map<String, Integer> r = k.logs.purge();
        assertTrue(r.get("queryLog") >= 1);
        assertEquals(0, k.jdbc.queryForObject("SELECT count(*) FROM search_query_log WHERE query_norm = 'old query'", Map.of(), Integer.class));
        assertEquals(1, k.jdbc.queryForObject("SELECT count(*) FROM search_query_log WHERE query_norm = 'new query'", Map.of(), Integer.class));
    }

    @Test void erasingAUserRemovesWhatSearchKnowsAboutThem() {
        UUID user = UUID.randomUUID();
        k.logs.saveSettings(user, true, true, true);
        k.logs.remember(user, "something");
        k.logs.eraseUser(user);
        assertEquals(0, k.jdbc.queryForObject("SELECT count(*) FROM user_search_settings WHERE user_id = :u", Map.of("u", user), Integer.class));
        assertEquals(0, k.jdbc.queryForObject("SELECT count(*) FROM user_search_history WHERE user_id = :u", Map.of("u", user), Integer.class));
    }

    // ── feedback ────────────────────────────────────────────────────────────────

    @Test void feedbackIsValidatedAndBonusIsPositionCorrectedAndEvidenceGated() {
        UUID shown = k.add("fb1", UUID.randomUUID(), "olive harvest", "EMBEDDED", 100, 5, 1, 1, 1, 1);
        UUID other = k.add("fb2", UUID.randomUUID(), "olive harvest too", "EMBEDDED", 100, 5, 1, 1, 1, 1);
        long qid = k.jdbc.queryForObject("INSERT INTO search_query_log (user_hash, query_norm, query_cluster) VALUES ('h', 'olive harvest', 'harvest olive') RETURNING id", Map.of(), Long.class);
        List<FeedbackEvent> events = new ArrayList<>();
        for (int i = 0; i < 40; i++) { events.add(new FeedbackEvent(String.valueOf(qid), "POST", shown, 8, "IMPRESSION", null)); events.add(new FeedbackEvent(String.valueOf(qid), "POST", other, 0, "IMPRESSION", null)); }
        for (int i = 0; i < 10; i++) events.add(new FeedbackEvent(String.valueOf(qid), "POST", shown, 8, "CLICK", 3000));   // clicked while deep in the list
        for (int i = 0; i < 10; i++) events.add(new FeedbackEvent(String.valueOf(qid), "POST", other, 0, "CLICK", 3000));
        events.add(new FeedbackEvent("x", "POST", shown, 0, "NONSENSE", null));                                            // invalid: skipped
        events.add(new FeedbackEvent(null, "POST", null, 0, "CLICK", null));                                                // invalid: skipped
        int accepted = k.feedback.ingest(events);
        assertEquals(100, accepted);
        Map<UUID, Double> bonus = k.feedback.bonus("harvest olive", List.of(shown, other));
        assertTrue(bonus.get(shown) > bonus.get(other), "equal clicks, but the deep one is more telling: " + bonus);
        assertTrue(k.feedback.bonus("another cluster", List.of(shown)).isEmpty(), "aggregated per query cluster only");
        UUID thin = k.add("fb3", UUID.randomUUID(), "olive thin", "EMBEDDED", 1, 0, 0, 0, 0, 1);
        k.feedback.ingest(List.of(new FeedbackEvent(String.valueOf(qid), "POST", thin, 0, "IMPRESSION", null), new FeedbackEvent(String.valueOf(qid), "POST", thin, 0, "CLICK", null)));
        assertFalse(k.feedback.bonus("harvest olive", List.of(thin)).containsKey(thin), "too little evidence earns nothing");
    }

    // ── suggestions ─────────────────────────────────────────────────────────────

    @Test void tagSuggestionsPrefixLooseAndBannedSuppressed() {
        k.add("su1", UUID.randomUUID(), "x #ڕێکەوت #çiya #oliveoil", "EMBEDDED", 10, 1, 0, 0, 0, 1);
        k.suggestions.refresh();
        assertTrue(k.suggestions.suggest(null, "#oliv", Set.of(), 5).suggestions().stream().anyMatch(s -> s.text().equals("#oliveoil")));
        assertTrue(k.suggestions.suggest(null, "ciy", Set.of(), 5).suggestions().stream().anyMatch(s -> s.text().equals("#çiya")), "diacritic-free prefix");
        assertTrue(k.suggestions.suggest(null, "ريك", Set.of(), 5).suggestions().stream().anyMatch(s -> s.text().equals("#ڕێکەوت")), "Arabic-keyboard prefix of a Sorani tag");
        k.jdbc.update("UPDATE tags SET status = 'BANNED' WHERE canonical_key = 'oliveoil'", Map.of());
        k.suggestions.refresh();
        assertTrue(k.suggestions.suggest(null, "#oliv", Set.of(), 5).suggestions().stream().noneMatch(s -> s.text().equals("#oliveoil")));
    }

    @Test void popularQueriesNeedKDistinctUsersAndSkipSensitive() {
        for (int i = 0; i < 4; i++) k.jdbc.update("INSERT INTO search_query_log (user_hash, query_norm, language, zero_result) VALUES (:h, 'rare topic here', 'en', false)", Map.of("h", "u" + i));
        for (int i = 0; i < 5; i++) k.jdbc.update("INSERT INTO search_query_log (user_hash, query_norm, language, zero_result) VALUES (:h, 'popular topic here', 'en', false)", Map.of("h", "p" + i));
        k.jdbc.update("INSERT INTO search_sensitive_terms (term_key) VALUES ('sensitiveword')", Map.of());
        for (int i = 0; i < 6; i++) k.jdbc.update("INSERT INTO search_query_log (user_hash, query_norm, language, zero_result) VALUES (:h, 'about sensitiveword now', 'en', false)", Map.of("h", "s" + i));
        k.suggestions.refresh();
        List<String> texts = k.suggestions.suggest(null, "topic", Set.of("QUERY"), 10).suggestions().stream().map(Suggestion::text).toList();
        assertFalse(texts.contains("rare topic here"), "four people is not enough to suggest a query");
        List<String> p = k.suggestions.suggest(null, "popular", Set.of("QUERY"), 10).suggestions().stream().map(Suggestion::text).toList();
        assertTrue(p.contains("popular topic here"));
        assertTrue(k.suggestions.suggest(null, "about", Set.of("QUERY"), 10).suggestions().isEmpty(), "sensitive terms are never suggested");
    }

    @Test void recentSearchesComeFirstAndOnlyForTheOwner() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        k.logs.remember(a, "olive harvest");
        List<Suggestion> mine = k.suggestions.suggest(a, "oli", Set.of(), 5).suggestions();
        assertEquals("RECENT", mine.get(0).type());
        assertTrue(k.suggestions.suggest(b, "oli", Set.of(), 5).suggestions().stream().noneMatch(s -> "RECENT".equals(s.type())));
    }

    // ── trending ────────────────────────────────────────────────────────────────

    @Test void trendingNeedsDistinctAuthorsAndCapsEachAccount() {
        UUID spammer = UUID.randomUUID();
        for (int i = 0; i < 12; i++) k.add("tr-s" + i, spammer, "post " + i + " #solo_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);     // one account, many posts
        for (int i = 0; i < 6; i++) k.add("tr-g" + i, UUID.randomUUID(), "post " + i + " #group_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);
        k.trending.refresh();
        List<String> keys = k.trending.trending("ALL", 20).tags().stream().map(TrendingItem::key).toList();
        assertTrue(keys.contains("group_trend"), keys.toString());
        assertFalse(keys.contains("solo_trend"), "one account cannot make a tag trend");
    }

    @Test void trendingCandidatesWaitForApprovalWhenAutoApproveIsOff() {
        k.props.getTrending().setAutoApprove(false);
        for (int i = 0; i < 6; i++) k.add("ta" + i, UUID.randomUUID(), "post " + i + " #held_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);
        k.trending.refresh();
        assertTrue(k.trending.trending("ALL", 20).tags().stream().noneMatch(t -> t.key().equals("held_trend")), "not shown before an admin approves");
        long id = k.tags.byCanonical("held_trend").orElseThrow().id();
        k.trending.setState(id, "ALL", "AUTO");
        assertTrue(k.trending.trending("ALL", 20).tags().stream().anyMatch(t -> t.key().equals("held_trend")));
        k.props.getTrending().setAutoApprove(true);
    }

    @Test void adminPinAndSuppressSurviveRecomputation() {
        for (int i = 0; i < 6; i++) k.add("tp" + i, UUID.randomUUID(), "post " + i + " #pin_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);
        for (int i = 0; i < 6; i++) k.add("tq" + i, UUID.randomUUID(), "post " + i + " #hide_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);
        k.trending.refresh();
        long pin = k.tags.byCanonical("pin_trend").orElseThrow().id(), hide = k.tags.byCanonical("hide_trend").orElseThrow().id();
        k.trending.setState(pin, "ALL", "PINNED");
        k.trending.setState(hide, "ALL", "SUPPRESSED");
        k.trending.refresh();
        List<TrendingItem> items = k.trending.trending("ALL", 20).tags();
        assertEquals("pin_trend", items.get(0).key());
        assertTrue(items.get(0).pinned());
        assertTrue(items.stream().noneMatch(t -> t.key().equals("hide_trend")));
    }

    @Test void trendingNeverShowsTagsThatAreNotActive() {
        for (int i = 0; i < 6; i++) k.add("tn" + i, UUID.randomUUID(), "post " + i + " #review_trend", "EMBEDDED", 10, 1, 0, 0, 0, 0);
        k.jdbc.update("UPDATE tags SET status = 'PENDING_REVIEW' WHERE canonical_key = 'review_trend'", Map.of());
        k.trending.refresh();
        assertTrue(k.trending.trending("ALL", 20).tags().stream().noneMatch(t -> t.key().equals("review_trend")));
    }
}
