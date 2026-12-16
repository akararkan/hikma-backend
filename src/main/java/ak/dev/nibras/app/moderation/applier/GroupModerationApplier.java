package ak.dev.nibras.app.moderation.applier;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.util.ChatModeration;
import ak.dev.nibras.app.moderation.entity.ModerationCase;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.enums.ModerationStatus;
import ak.dev.nibras.app.moderation.repository.ModerationCaseRepository;
import ak.dev.nibras.app.moderation.service.ModerationApplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Releases or hides a group whose title/description was held at creation time.
 *
 * <p>Only the held-on-<em>create</em> case reaches here. Group <em>edits</em>
 * follow the roadmap's strict policy (§5.5) and are refused outright when the
 * verdict is anything but a clear pass, so an edit never leaves unpublished text
 * on a live group for an applier to resolve. Such a case still settles and still
 * drives this applier — and correctly finds nothing to do, because the wording it
 * scored was never written.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GroupModerationApplier implements ModerationApplier {

    private final ConversationRepository conversationRepo;
    private final ModerationCaseRepository caseRepository;

    @Override
    public ModeratedEntityType supports() {
        return ModeratedEntityType.CONVERSATION;
    }

    @Override
    public void onApproved(ModerationCase moderationCase) {
        Conversation c = load(moderationCase);
        if (c == null) return;
        if (!ChatModeration.held(c.getModerationStatus())) return;   // re-drive
        if (superseded(moderationCase)) return;

        c.setModerationStatus(null);
        conversationRepo.save(c);
        log.info("[MODERATION] group {} approved", c.getId());
    }

    @Override
    public void onRejected(ModerationCase moderationCase) {
        Conversation c = load(moderationCase);
        if (c == null) return;
        // The strict §5.5 edit policy refuses a title/description that does not
        // clear inline, so the row still carries the PREVIOUSLY APPROVED wording
        // while that refused revision goes on to settle. Only content that is
        // actually held may be taken down here.
        if (!ChatModeration.held(c.getModerationStatus())) return;
        if (ModerationStatus.REJECTED.name().equals(c.getModerationStatus())) return;
        if (superseded(moderationCase)) return;

        c.setModerationStatus(ModerationStatus.REJECTED.name());
        conversationRepo.save(c);
        log.info("[MODERATION] group {} rejected", c.getId());
    }

    /** A later edit that cleared inline supersedes an older pending verdict. */
    private boolean superseded(ModerationCase moderationCase) {
        return caseRepository
                .findFirstByEntityTypeAndEntityRefOrderByRevisionDesc(
                        supports(), moderationCase.getEntityRef())
                .map(latest -> latest.getRevision() > moderationCase.getRevision())
                .orElse(false);
    }

    private Conversation load(ModerationCase moderationCase) {
        try {
            UUID id = UUID.fromString(moderationCase.getEntityRef());
            Conversation c = conversationRepo.findById(id).orElse(null);
            if (c == null || c.getDeletedAt() != null) {
                log.debug("[MODERATION] conversation {} gone before verdict applied", id);
                return null;
            }
            return c;
        } catch (IllegalArgumentException badRef) {
            log.warn("[MODERATION] case {} has a non-UUID conversation ref '{}'",
                    moderationCase.getId(), moderationCase.getEntityRef());
            return null;
        }
    }
}
