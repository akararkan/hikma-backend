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
}
