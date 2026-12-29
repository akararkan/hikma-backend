package ak.dev.nibras.app.search.tag;

import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import ak.dev.nibras.app.search.SearchProperties;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A hashtag on the word list is dropped from the item (the item itself stays) and costs one text-free decision; with the check absent nothing changes. */
class TagTextModTest {

    final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    final TagService tags = new TagService(jdbc, new SearchProperties(), mock(org.springframework.context.ApplicationEventPublisher.class));
    final TextModerationService textMod = mock(TextModerationService.class);
    final UUID post = UUID.randomUUID(), author = UUID.randomUUID();

    @Test
    void everyTagTheWordListRefusesIsDroppedAndNothingIsAttached() {
        ReflectionTestUtils.setField(tags, "textMod", textMod);
        when(textMod.tagAllowed(eq(author), anyString(), anyString(), anyString())).thenReturn(false);
        List<TagService.Assigned> out = tags.assign("POST", post, "words #placeholdertag #anothertag", author);
        assertThat(out).isEmpty();
        verify(textMod).tagAllowed(author, "TAG_ASSIGN:POST", post.toString(), "placeholdertag");
        verify(textMod).tagAllowed(author, "TAG_ASSIGN:POST", post.toString(), "anothertag");
        verify(jdbc, never()).update(org.mockito.ArgumentMatchers.contains("INSERT INTO content_tags"), any(org.springframework.jdbc.core.namedparam.SqlParameterSource.class));
    }

    @Test
    void theOldThreeArgumentCallAsksWithNoAuthorAndWithoutTheCheckNothingIsAsked() {
        ReflectionTestUtils.setField(tags, "textMod", textMod);
        when(textMod.tagAllowed(any(), anyString(), anyString(), anyString())).thenReturn(false);
        tags.assign("POST", post, "#placeholdertag");
        verify(textMod).tagAllowed(null, "TAG_ASSIGN:POST", post.toString(), "placeholdertag");
        ReflectionTestUtils.setField(tags, "textMod", null);
        org.mockito.Mockito.clearInvocations(textMod);
        try { tags.assign("POST", post, "#placeholdertag"); } catch (RuntimeException ignored) { /* the mocked database has no tag table: only the absence of the call matters */ }
        verify(textMod, never()).tagAllowed(any(), anyString(), anyString(), anyString());
    }
}
