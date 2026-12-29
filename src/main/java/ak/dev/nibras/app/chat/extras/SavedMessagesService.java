package ak.dev.nibras.app.chat.extras;

import ak.dev.nibras.app.chat.dto.response.ConversationResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatConversationFactory;
import ak.dev.nibras.app.common.exception.AppException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

/**
 * BF1: "Saved messages" (spec §8 P2) — a private conversation with yourself for notes, files and forwarded messages.
 *
 * <p>It is an ordinary conversation of type {@code SAVED} with one member (the owner), so EVERYTHING that works in a
 * chat works here (text, files, voice, pins, stars, search in chat, forwarding into it) through the existing APIs,
 * addressed by its id. Nobody else can be added or delivered to: the send path only lets the owner write, it is never
 * a message request, and chat search is per-member anyway, so nothing in it is ever visible to anyone else.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SavedMessagesService {

    private final ChatExtrasProperties props;
    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final ChatConversationFactory factory;
    private final ChatMapper mapper;

    /** The caller's saved-messages conversation, created on first use. Idempotent and race-safe. */
    public ConversationResponse getOrCreate(UUID userId) {
        if (!props.getSaved().isEnabled()) {
            throw new AppException("This feature is not available right now.", HttpStatus.NOT_FOUND, "CHAT_FEATURE_DISABLED",
                    Map.of("feature", "SAVED_MESSAGES", "i18nKey", "chat.feature.disabled"));
        }
        String key = ChatConversationFactory.savedKey(userId);
        Conversation c = conversations.findByDirectKey(key).orElse(null);
        if (c == null) {
            UUID id;
            try {
                id = factory.createSaved(userId);
            } catch (DataIntegrityViolationException race) {
                id = conversations.findByDirectKey(key).map(Conversation::getId)
                        .orElseThrow(() -> race);                          // a genuinely different integrity problem
            }
            c = conversations.findById(id).orElseThrow();
        }
        if (c.getDeletedAt() != null) {
            // Never happens through the API (deleting it only clears it for the owner); repair rather than fail.
            c.setDeletedAt(null);
            conversations.save(c);
        }
        ConversationMember me = members.findMember(c.getId(), userId).orElse(null);
        return mapper.toConversation(c, me, null);
    }
}
