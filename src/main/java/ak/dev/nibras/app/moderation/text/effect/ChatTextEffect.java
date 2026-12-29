package ak.dev.nibras.app.moderation.text.effect;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.service.MessageService;
import ak.dev.nibras.app.moderation.enums.ModeratedEntityType;
import ak.dev.nibras.app.moderation.service.ModerationSubmission;
import ak.dev.nibras.app.moderation.text.job.RescanEffect;
import ak.dev.nibras.app.moderation.text.job.RescanSource;
import ak.dev.nibras.app.moderation.text.service.TextModerationService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * The rescan lane and the review/appeal overturn for a CHAT message (text moderation v2). A chat message is never refused by a score (BRIEF 7.3), so a
 * late check can only mark a delivered message LIMITED ({@code message.updated {conversationId, messageId, limited:true}} to the members, no text),
 * with one exception: {@code escalate} (child safety) takes it down with the same tombstone the existing chat applier writes.
 *
 * <p>Only the body is read again (a poll, a place or a contact name has no rescan; they are decided once at send time).</p>
 */
@Component
public class ChatTextEffect implements RescanSource, RescanEffect {

    private final MessageByIdRepository messages;
    private final ObjectProvider<MessageService> service;

    public ChatTextEffect(MessageByIdRepository messages, ObjectProvider<MessageService> service) {
        this.messages = messages;
        this.service = service;
    }

    @Override
    public boolean supports(String entityType) {
        return "CHAT_MESSAGE".equals(entityType);
    }

    @Override
    public Optional<Item> load(String entityType, String entityRef) {
        MessageByIdEntity m = find(entityRef);
        if (m == null || Boolean.TRUE.equals(m.getDeleted()) || m.getSenderId() == null || m.getBody() == null || m.getBody().isBlank()) return Optional.empty();
        if (m.getModerationStatus() != null && !m.getModerationStatus().isBlank() && !"APPROVED".equalsIgnoreCase(m.getModerationStatus())) return Optional.empty();
        return Optional.of(new Item(ModerationSubmission.of(ModeratedEntityType.CHAT_MESSAGE, entityRef, m.getSenderId())
                .parent(m.getConversationId() == null ? null : m.getConversationId().toString()).field("body", m.getBody()), false));
    }

    @Override
    public void raise(String entityType, String entityRef, TextModerationService.Verdict verdict) {
        MessageByIdEntity m = find(entityRef);
        if (m == null) return;
        MessageService svc = service.getIfAvailable();
        if (svc == null) return;
        switch (verdict.action()) {
            case "escalate" -> svc.tombstoneDelivered(m.getMessageId());
            case "limit", "hold", "block" -> svc.limitDelivered(m.getMessageId());
            default -> { /* allow / nudge */ }
        }
    }

    @Override
    public void release(String entityType, String entityRef, String action) {
        MessageByIdEntity m = find(entityRef);
        MessageService svc = service.getIfAvailable();
        if (m == null || svc == null) return;
        svc.unlimit(m.getMessageId());
    }

    private MessageByIdEntity find(String ref) {
        try {
            return messages.findById(Long.parseLong(ref)).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
