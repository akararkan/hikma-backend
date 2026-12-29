package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.entity.ConversationMember;
import ak.dev.nibras.app.common.cache.RateLimiter;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * The server-side gate every group message passes after the legacy send-permission check: announcement mode, media /
 * link / poll permissions, the newcomer limit and the {@code @everyone} rule (spec §7.3, §7.5). The client greys
 * controls out from {@code myPermissions}, but nothing here trusts the client. A no-op for direct chats and when
 * {@code nibras.chat.groups.enabled=false}.
 */
@Component
@RequiredArgsConstructor
public class GroupSendPolicy {

    private final GroupProperties props;
    private final RateLimiter rateLimiter;

    private static final Map<GroupRules.SendDenial, String> TEXT = Map.of(
            GroupRules.SendDenial.NOT_A_MEMBER, "You are not a member of this conversation.",
            GroupRules.SendDenial.READ_ONLY, "You can read this group but not post in it.",
            GroupRules.SendDenial.ANNOUNCEMENT_MODE, "Only admins can send messages in this group.",
            GroupRules.SendDenial.MEDIA_ADMINS_ONLY, "Only admins can send photos, videos, voice messages and files in this group.",
            GroupRules.SendDenial.LINKS_ADMINS_ONLY, "Only admins can send links in this group.",
            GroupRules.SendDenial.POLLS_ADMINS_ONLY, "Only admins can create polls in this group.",
            GroupRules.SendDenial.NEWCOMER_LIMIT, "New members can't send links or media yet. Please try again a little later.",
            GroupRules.SendDenial.EVERYONE_ADMINS_ONLY, "Only admins can mention everyone.");

    /**
     * @param messageType {@code MessageType} name; a poll payload counts as POLL
     * @throws ForbiddenException with a stable {@code errorCode} (the {@link GroupRules.SendDenial} name)
     */
    public void authorize(Conversation convo, ConversationMember member, String messageType, String body, boolean hasPoll) {
        if (!props.isEnabled() || convo == null || !convo.isGroup()) return;
        boolean everyone = GroupRules.mentionsEveryone(body);
        var denial = GroupRules.checkSend(member.getRole(), member.getStatus(), convo.getGroupSettings(), member.getJoinedAt(),
                LocalDateTime.now(), hasPoll ? "POLL" : messageType, GroupRules.containsLink(body), everyone);
        if (denial.isPresent()) throw new ForbiddenException(TEXT.get(denial.get()), denial.get().name());
        if (everyone) {
            rateLimiter.check("chat-everyone-" + convo.getId(), member.getId().getUserId(),
                    props.getMentionEveryonePerHour(), Duration.ofHours(1));
        }
    }
}
