package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.enums.MemberRole;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * The transactional insert for a DIRECT conversation, kept in its own bean so the
 * caller can run it through the Spring proxy and catch a unique-constraint
 * violation cleanly (PostgreSQL aborts the transaction on the violation, so the
 * race-recovery re-fetch must happen outside it).
 */
@Service
@RequiredArgsConstructor
public class ChatConversationFactory {

    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;

    /**
     * Insert a new DIRECT conversation and both member rows. Throws
     * {@link org.springframework.dao.DataIntegrityViolationException} if the
     * {@code direct_key} was concurrently taken — the caller recovers by
     * re-fetching the winner.
     */
    @Transactional
    public UUID createDirect(UUID creatorId, UUID recipientId, String directKey) {
        Conversation c = conversationRepo.save(Conversation.builder()
                .type(ConversationType.DIRECT)
                .ownerId(creatorId)
                .directKey(directKey)
                .memberCount(2)
                .build());
        // DIRECT participants are both plain members (roles apply only to groups).
        memberRepo.insert(ConversationMember.of(c, creatorId, MemberRole.MEMBER));
        memberRepo.insert(ConversationMember.of(c, recipientId, MemberRole.MEMBER));
        return c.getId();
    }

    /**
     * BF1: the owner's "Saved messages" conversation. Same race contract as {@link #createDirect}: the unique
     * {@code direct_key} ({@code saved:<owner>}) makes a concurrent second create fail, and the caller re-fetches.
     */
    @Transactional
    public UUID createSaved(UUID ownerId) {
        Conversation c = conversationRepo.save(Conversation.builder()
                .type(ConversationType.SAVED)
                .ownerId(ownerId)
                .directKey(savedKey(ownerId))
                .title("Saved messages")
                .memberCount(1)
                .build());
        memberRepo.insert(ConversationMember.of(c, ownerId, MemberRole.OWNER));
        return c.getId();
    }

    public static String savedKey(UUID ownerId) { return "saved:" + ownerId; }
}
