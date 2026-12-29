package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.dto.request.SaveDraftRequest;
import ak.dev.nibras.app.chat.dto.response.DraftResponse;
import ak.dev.nibras.app.chat.entity.ConversationDraft;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.repository.ConversationDraftRepository;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/**
 * Per-user unsent drafts (Telegram drafts) — save overwrites, sending the
 * message clears it (done in {@code MessageService.send}), and an explicit
 * DELETE clears it too.
 */
@Service
@RequiredArgsConstructor
public class ChatDraftService {

    private final ConversationDraftRepository draftRepo;
    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;

    @Transactional
    public DraftResponse save(UUID conversationId, UUID userId, SaveDraftRequest req) {
        requireMember(conversationId, userId);
        ConversationDraft d = draftRepo.findByUserIdAndConversationId(userId, conversationId)
                .orElseGet(() -> ConversationDraft.builder()
                        .userId(userId).conversationId(conversationId).build());
        d.setBody(req.getBody());
        d.setMedia(req.getMedia());
        d.setReplyToId(req.getReplyToId());
        return toResponse(draftRepo.save(d));
    }

    @Transactional(readOnly = true)
    public DraftResponse get(UUID conversationId, UUID userId) {
        requireMember(conversationId, userId);
        return draftRepo.findByUserIdAndConversationId(userId, conversationId)
                .map(this::toResponse)
                .orElseThrow(() -> new ResourceNotFoundException("Draft", "conversationId", conversationId));
    }

    /**
     * BF1: every draft of the caller (text + selected attachment ids + reply target), newest first, for cross-device
     * draft sync. Drafts of conversations the caller can no longer read are left out.
     */
    @Transactional(readOnly = true)
    public List<DraftResponse> listMine(UUID userId, int limit) {
        int n = Math.max(1, Math.min(limit, 200));
        return draftRepo.findAllForUser(userId, n).stream()
                .filter(d -> memberRepo.findMember(d.getConversationId(), userId).map(ConversationMember::canRead).orElse(false))
                .map(this::toResponse)
                .toList();
    }

    @Transactional
    public void delete(UUID conversationId, UUID userId) {
        draftRepo.deleteByUserIdAndConversationId(userId, conversationId); // idempotent
    }

    private void requireMember(UUID conversationId, UUID userId) {
        conversationRepo.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        memberRepo.findMember(conversationId, userId)
                .filter(ConversationMember::canRead)
                .orElseThrow(() -> new ForbiddenException(
                        ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
    }

    private DraftResponse toResponse(ConversationDraft d) {
        return new DraftResponse(d.getConversationId(), d.getBody(), d.getMedia(),
                d.getReplyToId(), d.getUpdatedAt());
    }
}
