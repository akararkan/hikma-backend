package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.common.exception.AppException;
import ak.dev.nibras.app.common.tag.controller.TagController;
import ak.dev.nibras.app.common.tag.entity.TagCounterEntity;
import ak.dev.nibras.app.common.tag.entity.TrendingTagEntity;
import ak.dev.nibras.app.common.tag.repository.TrendingTagRepository;
import ak.dev.nibras.app.common.tag.service.ContentTagService;
import ak.dev.nibras.app.post.cassandra.controller.CassandraHashtagController;
import ak.dev.nibras.app.post.cassandra.service.CassandraHashtagService;
import ak.dev.nibras.app.search.text.TextNormalizer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The legacy tag surfaces honour the new tag moderation state: banned / hidden → 404 (no page, no count), restricted / pending →
 * page OK but never promoted (trending, autocomplete), a lookup failure never exposes a possibly-banned tag.
 */
class LegacyTagGateTest {

    final TagService tags = mock(TagService.class);
    final Map<String, TagService.Status> states = new HashMap<>();

    LegacyTagGate gate() {
        when(tags.statusOf(anyCollection())).thenAnswer(inv -> {
            Collection<String> raw = inv.getArgument(0);
            Map<String, TagService.Status> out = new LinkedHashMap<>();
            for (String r : raw) {
                TextNormalizer.TagKeys k = TextNormalizer.tagKeys(r);
                if (k != null) out.put(k.canonical(), states.getOrDefault(k.canonical(), TagService.Status.ACTIVE));
            }
            return out;
        });
        return new LegacyTagGate(tags);
    }

    private void state(String raw, TagService.Status s) { states.put(TextNormalizer.tagKeys(raw).canonical(), s); }

    @Test void stateTable() {
        state("spam", TagService.Status.BANNED);
        state("secret", TagService.Status.HIDDEN);
        state("edgy", TagService.Status.RESTRICTED);
        state("fresh", TagService.Status.PENDING_REVIEW);
        LegacyTagGate g = gate();

        for (String t : List.of("spam", "secret")) {
            AppException e = assertThrows(AppException.class, () -> g.requireViewable(t), t);
            assertEquals(HttpStatus.NOT_FOUND, e.getStatus());
            assertEquals(LegacyTagGate.TAG_NOT_FOUND, e.getErrorCode());
            assertFalse(g.promotable(t));
        }
        for (String t : List.of("edgy", "fresh")) {
            assertDoesNotThrow(() -> g.requireViewable(t), t);   // exact-match page still works
            assertFalse(g.promotable(t), t + " must never be promoted");
        }
        assertDoesNotThrow(() -> g.requireViewable("olive"));
        assertTrue(g.promotable("olive"), "unknown legacy tags behave as before");
        assertTrue(g.promotable(null));
    }

    @Test void aFailedLookupNeverExposesATag() {
        when(tags.statusOf(anyCollection())).thenThrow(new RuntimeException("db down"));
        LegacyTagGate g = new LegacyTagGate(tags);
        AppException e = assertThrows(AppException.class, () -> g.requireViewable("olive"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatus());
        assertFalse(g.promotable("olive"));
    }

    @Test void answersAreCachedAndAdminChangesClearTheCache() {
        LegacyTagGate g = gate();
        g.statusOf("olive"); g.statusOf("olive"); g.statusOf("OLIVE");
        verify(tags, times(1)).statusOf(anyCollection());
        g.invalidate();
        g.statusOf("olive");
        verify(tags, times(2)).statusOf(anyCollection());
        verify(tags).onInvalidate(any());   // registered with TagService so admin bans / hides clear it
    }

    @Test void legacyTagControllerHonoursTheState() {
        state("spam", TagService.Status.BANNED);
        state("edgy", TagService.Status.RESTRICTED);
        LegacyTagGate g = gate();
        TrendingTagRepository trending = mock(TrendingTagRepository.class);
        ContentTagService content = mock(ContentTagService.class);
        TagController c = new TagController(trending, content, g);

        when(trending.topForScope(anyString(), anyInt())).thenReturn(List.of(trend("spam", 90), trend("edgy", 80), trend("olive", 70), trend("fig", 60)));
        assertEquals(List.of("olive", "fig"), c.trending("ALL", 10).stream().map(TagController.TrendingTag::tag).toList());
        assertEquals(1, c.trending("ALL", 1).size(), "limit still respected after filtering");

        when(content.prefixSearch(anyString(), anyString(), anyInt())).thenReturn(List.of(counter("spam"), counter("edgy"), counter("olive")));
        assertEquals(List.of("olive"), c.search("o", "ALL", 10).stream().map(TagController.TagSuggestion::tag).toList());

        assertThrows(AppException.class, () -> c.content("spam", 20, null));
        assertThrows(AppException.class, () -> c.usage("spam", "ALL"));
        verify(content, never()).contentForTag(eq("spam"), anyInt());
        assertDoesNotThrow(() -> c.content("edgy", 20, null), "restricted: exact-match page allowed");
    }

    @Test void legacyHashtagFeedHonoursTheState() {
        state("spam", TagService.Status.BANNED);
        state("secret", TagService.Status.HIDDEN);
        CassandraHashtagService hashtags = mock(CassandraHashtagService.class);
        CassandraHashtagController c = new CassandraHashtagController(hashtags, gate());
        assertThrows(AppException.class, () -> c.postsForTag("spam", 20, null));
        assertThrows(AppException.class, () -> c.postsForTag("secret", 20, null));
        assertThrows(AppException.class, () -> c.usage("spam"));
        verifyNoInteractions(hashtags);
        c.postsForTag("olive", 20, null);
        verify(hashtags).postsForTag("olive", 20);
    }

    @Test void spellingTricksOfABannedTagAreCaughtThroughTagService() {
        // TagService.statusOf does the loose-key / alias matching; the gate passes the raw string through untouched.
        LegacyTagGate g = gate();
        g.statusOf("سپام");
        verify(tags).statusOf(List.of("سپام"));
    }

    private static TrendingTagEntity trend(String tag, long n) {
        TrendingTagEntity t = new TrendingTagEntity();
        t.setTag(tag); t.setUsageCount(n);
        return t;
    }

    private static TagCounterEntity counter(String tag) {
        TagCounterEntity t = new TagCounterEntity();
        t.setTag(tag); t.setUsageCount(5L);
        return t;
    }
}
