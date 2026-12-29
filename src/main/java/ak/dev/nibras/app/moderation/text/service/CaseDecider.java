package ak.dev.nibras.app.moderation.text.service;

import java.util.UUID;

/** Publishes or hides a HELD item through the existing appliers ({@code ContentModerationService.decideManually}). */
@FunctionalInterface
public interface CaseDecider {
    void decide(UUID caseId, boolean approve, String reason, UUID adminId);
}
