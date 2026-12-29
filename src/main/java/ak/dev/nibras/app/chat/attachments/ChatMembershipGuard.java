package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.chat.enums.GroupAction;
import ak.dev.nibras.app.chat.enums.MemberStatus;
import ak.dev.nibras.app.chat.enums.SendDecision;
import ak.dev.nibras.app.chat.permission.ChatPermissionEngine;
import ak.dev.nibras.app.chat.permission.GroupPermissions;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.common.messages.ChatMessages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * "Is this person CURRENTLY allowed in this conversation?" — the one question every chat-media, voice and
 * location endpoint asks first (spec §2.4: access follows CURRENT membership, so a removed member loses access to
 * old files too). It re-uses the existing permission engine and group permissions; it adds nothing to them.
 */
@Component
@RequiredArgsConstructor
public class ChatMembershipGuard {

    private final ConversationRepository conversations;
    private final ConversationMemberRepository members;
    private final ChatPermissionEngine permissionEngine;

    public record Access(Conversation conversation, ConversationMember member, SendDecision decision, UUID directPeer) {
        /** A stranger's first contact: the thread is still a Message Request, so media is restricted (spec §4.4 rule 7). */
        public boolean inMessageRequest() { return decision == SendDecision.ROUTE_TO_REQUEST; }
    }

    /** Active (or restricted-read-only) member of an existing conversation — the viewing right. */
    public Access requireViewer(UUID conversationId, UUID userId) {
        Conversation convo = conversations.findById(conversationId)
                .filter(c -> c.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", conversationId));
        ConversationMember m = members.findMember(conversationId, userId)
                .filter(x -> x.getStatus() == MemberStatus.ACTIVE || x.getStatus() == MemberStatus.RESTRICTED)
                .filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ForbiddenException(ChatMessages.NOT_A_MEMBER_MSG, ChatMessages.NOT_A_MEMBER));
        return new Access(convo, m, SendDecision.ALLOW, null);
    }

    /** True/false form for callers that must not reveal the reason (URL signing answers 404 either way). */
    public boolean canView(UUID conversationId, UUID userId) {
        try { requireViewer(conversationId, userId); return true; }
        catch (RuntimeException e) { return false; }
    }

    /** The sending right: viewer + not restricted + group permission + not blocked (direct). */
    public Access requireSender(UUID conversationId, UUID userId) {
        Access a = requireViewer(conversationId, userId);
        Conversation convo = a.conversation();
        ConversationMember m = a.member();
        if (m.getStatus() == MemberStatus.RESTRICTED) {
            throw new ForbiddenException(ChatMessages.RESTRICTED_POSTING_MSG, ChatMessages.READ_ONLY);
        }
        if (convo.isGroup()) {
            if (!GroupPermissions.can(m.getRole(), GroupAction.SEND_MESSAGE, null, convo.getGroupSettings())) {
                throw new ForbiddenException(ChatMessages.ADMINS_ONLY_SEND_MSG, ChatMessages.ADMINS_ONLY);
            }
            return new Access(convo, m, SendDecision.ALLOW, null);
        }
        UUID peer = members.findActiveMemberIds(conversationId).stream().filter(id -> !id.equals(userId)).findFirst().orElse(null);
        SendDecision decision = peer == null ? SendDecision.ALLOW : permissionEngine.authorizeDirectSend(userId, peer);
        if (decision == SendDecision.DENY) {
            // Same neutral answer a normal send gives — never hint that the other side blocked the sender.
            throw new ForbiddenException(ChatMessages.INTERACTION_NOT_ALLOWED_MSG, ChatMessages.BLOCKED);
        }
        return new Access(convo, m, decision, peer);
    }
}
