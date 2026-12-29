package ak.dev.nibras.app.common.controller;

import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.common.service.MentionSuggestionService;
import ak.dev.nibras.app.user.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** The @mention picker is a composer helper for signed-in people: no token, no answer, and the suggestion service is never reached. */
class MentionSuggestAuthTest {

    @Test
    void suggestAnswers401WithoutAUserAndDoesNotQuery() {
        MentionSuggestionService svc = mock(MentionSuggestionService.class);
        MentionController c = new MentionController(svc, mock(UserActivityService.class), mock(ak.dev.nibras.app.post.cassandra.repository.MentionByUserRepository.class),
                mock(ak.dev.nibras.app.user.repository.UserRepository.class));
        ResponseEntity<?> r = c.suggest("a", 10, null);
        assertEquals(401, r.getStatusCode().value());
        verifyNoInteractions(svc);
    }

    @Test
    void suggestStillWorksForASignedInUser() {
        MentionSuggestionService svc = mock(MentionSuggestionService.class);
        UUID id = UUID.randomUUID();
        when(svc.suggest("a", 10, id)).thenReturn(List.of());
        MentionController c = new MentionController(svc, mock(UserActivityService.class), mock(ak.dev.nibras.app.post.cassandra.repository.MentionByUserRepository.class),
                mock(ak.dev.nibras.app.user.repository.UserRepository.class));
        User u = mock(User.class);
        when(u.getId()).thenReturn(id);
        assertEquals(200, c.suggest("a", 10, u).getStatusCode().value());
    }

    /** Review fix LOW 9: a LIMITED query (text moderation, search surface) gets no suggestions and is not kept in the lookup history. */
    @Test
    void aLimitedMentionQueryIsAnsweredEmptyAndNeverStored() {
        MentionSuggestionService svc = mock(MentionSuggestionService.class);
        UserActivityService activity = mock(UserActivityService.class);
        UUID id = UUID.randomUUID();
        MentionController c = new MentionController(svc, activity, mock(ak.dev.nibras.app.post.cassandra.repository.MentionByUserRepository.class),
                mock(ak.dev.nibras.app.user.repository.UserRepository.class));
        ak.dev.nibras.app.moderation.text.service.TextSearchGate gate = mock(ak.dev.nibras.app.moderation.text.service.TextSearchGate.class);
        when(gate.limited(id, "placeholder")).thenReturn(true);
        c.setTextGate(gate);
        User u = mock(User.class);
        when(u.getId()).thenReturn(id);
        ResponseEntity<List<ak.dev.nibras.app.common.service.MentionSuggestionService.Suggestion>> r = c.suggest("placeholder", 10, u);
        assertEquals(200, r.getStatusCode().value());
        assertEquals(List.of(), r.getBody());
        verifyNoInteractions(svc);
        verifyNoInteractions(activity);
    }
}
