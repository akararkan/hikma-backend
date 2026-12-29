package ak.dev.nibras.app.common.service;

import ak.dev.nibras.app.activity.service.UserActivityService;
import ak.dev.nibras.app.rabbitmq.event.user.MentionSource;
import ak.dev.nibras.app.rabbitmq.event.user.UserMentionedEvent;
import ak.dev.nibras.app.rabbitmq.publisher.UserMentionEventPublisher;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserBlockRepository;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** A reply's "@name" never tells someone twice: people already told through their own channel are left out. */
class MentionServiceExclusionTest {

    final UUID me = UUID.randomUUID(), bob = UUID.randomUUID(), carol = UUID.randomUUID();
    final UserRepository users = mock(UserRepository.class);
    final UserMentionEventPublisher publisher = mock(UserMentionEventPublisher.class);
    final MentionService service = new MentionService(users, mock(UserBlockRepository.class), publisher,
            mock(UserActivityService.class));

    private void known() {
        when(users.findActiveByUsernameIn(any())).thenReturn(List.of(
                User.builder().id(bob).username("bob").email("b@test").build(),
                User.builder().id(carol).username("carol").email("c@test").build()));
    }

    @Test
    void someoneAlreadyToldIsLeftOutAndTheRestAreStillMentioned() {
        known();
        service.scanAndPublish("@bob @carol hello", MentionSource.POST_COMMENT, UUID.randomUUID(), UUID.randomUUID(),
                me, "me", false, Set.of(bob));
        ArgumentCaptor<UserMentionedEvent> event = ArgumentCaptor.forClass(UserMentionedEvent.class);
        verify(publisher).publish(event.capture());
        assertEquals(Set.of(carol), event.getValue().getMentionedUserIds());
    }

    @Test
    void whenEveryoneWasAlreadyToldNothingIsPublished() {
        known();
        service.scanAndPublish("@bob @carol hello", MentionSource.POST_COMMENT, UUID.randomUUID(), UUID.randomUUID(),
                me, "me", false, Set.of(bob, carol));
        verify(publisher, never()).publish(any());
    }

    @Test
    void theOldCallStillMentionsEveryone() {
        known();
        service.scanAndPublish("@bob @carol hello", MentionSource.POST_COMMENT, UUID.randomUUID(), UUID.randomUUID(),
                me, "me", false);
        ArgumentCaptor<UserMentionedEvent> event = ArgumentCaptor.forClass(UserMentionedEvent.class);
        verify(publisher).publish(event.capture());
        assertEquals(Set.of(bob, carol), event.getValue().getMentionedUserIds());
    }
}
