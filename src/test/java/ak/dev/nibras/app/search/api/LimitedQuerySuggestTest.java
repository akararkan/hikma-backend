package ak.dev.nibras.app.search.api;

import ak.dev.nibras.app.moderation.text.service.TextSearchGate;
import ak.dev.nibras.app.search.SearchProperties;
import ak.dev.nibras.app.search.tag.TagService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Autocomplete for a LIMITED query is empty and touches nothing (no history, no database); a normal query is not asked about twice. */
class LimitedQuerySuggestTest {

    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final QueryLogService logs = mock(QueryLogService.class);
    final TextSearchGate gate = mock(TextSearchGate.class);
    final SuggestionService svc = new SuggestionService(jdbc, new SearchProperties(), mock(TagService.class), mock(PeopleSearch.class), logs,
            mock(SensitiveGuard.class), mock(StringRedisTemplate.class), new ObjectMapper());
    final UUID viewer = UUID.randomUUID();

    @Test
    void aLimitedQueryGetsNoSuggestionsAndNoHistoryAndNoQuery() {
        ReflectionTestUtils.setField(svc, "textGate", gate);
        when(gate.limited(viewer, "some words")).thenReturn(true);
        SearchDtos.SuggestResponse r = svc.suggest(viewer, "some words", Set.of(), 8);
        assertThat(r.suggestions()).isEmpty();
        verifyNoInteractions(jdbc, logs);
    }

    @Test
    void withTheGateAbsentTheQueryIsServedAsBefore() {
        // no gate: the first thing the service does is read the viewer's history (the recent-searches step), proving it did not stop early
        SearchDtos.SuggestResponse r = svc.suggest(viewer, "", Set.of(), 8);
        assertThat(r.suggestions()).isEmpty();
        org.mockito.Mockito.verify(logs).history(viewer, 20);
    }
}
