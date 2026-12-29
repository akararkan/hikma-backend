package ak.dev.nibras.app.moderation.text.service;

import ak.dev.nibras.app.moderation.service.ContentModerationService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class SpringCaseDecider implements CaseDecider {

    private final ContentModerationService moderation;

    @Autowired
    public SpringCaseDecider(@Lazy ContentModerationService moderation) {
        this.moderation = moderation;
    }

    @Override
    public void decide(UUID caseId, boolean approve, String reason, UUID adminId) {
        moderation.decideManually(caseId, approve, reason, adminId);
    }
}
