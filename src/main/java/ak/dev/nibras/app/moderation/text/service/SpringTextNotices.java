package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.service.ModerationNotifier;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class SpringTextNotices implements TextNotices {

    private final ModerationNotifier notifier;

    public SpringTextNotices(ModerationNotifier notifier) {
        this.notifier = notifier;
    }

    @Override
    public void appealAnswered(UUID userId, boolean overturned) {
        notifier.notifyAppealAnswer(userId, overturned);
    }

    @Override
    public void reviewOverturned(UUID userId) {
        notifier.notifyDecisionOverturned(userId);
    }
}
