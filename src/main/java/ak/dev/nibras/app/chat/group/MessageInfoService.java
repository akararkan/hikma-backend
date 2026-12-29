package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.chat.settings.ReceiptCursors;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.common.exception.ResourceNotFoundException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * "Message info" (spec §7.5): who has seen a message, and how many times it was forwarded. Receipts are CURSORS — one
 * read cursor per member per chat — so this never touches a per-message-per-member table. Only the sender may look,
 * only members who share read receipts are counted (the privacy setting is symmetric), and above
 * {@code seen-list-max-members} the answer is a COUNT, not a list of names.
 */
@Service
@RequiredArgsConstructor
public class MessageInfoService {

    private static final Duration FORWARD_COUNTER_TTL = Duration.ofDays(90);

    private final GroupProperties props;
    private final GroupStore store;
    private final MessageByIdRepository messageRepo;
    private final ConversationRepository conversationRepo;
    private final ChatSettingsService chatSettings;
    private final UserRepository userRepository;
    private final StringRedisTemplate redis;

    public record SeenPerson(UUID userId, String username, String fullName) {}

    public record Info(long messageId, Instant sentAt, Instant editedAt, int audience, int seenCount, int deliveredCount,
                       boolean listAvailable, List<SeenPerson> seenBy, int forwardCount, boolean forwardedMany) {}

    public void recordForward(long sourceMessageId) {
        try {
            String key = "chat:fwd:" + sourceMessageId;
            redis.opsForValue().increment(key);
            redis.expire(key, FORWARD_COUNTER_TTL);
        } catch (Exception ignored) { /* a counter must never fail a forward */ }
    }

    public int forwardCount(long messageId) {
        try {
            String v = redis.opsForValue().get("chat:fwd:" + messageId);
            return v == null ? 0 : Integer.parseInt(v);
        } catch (Exception e) { return 0; }
    }

    public Info info(long messageId, UUID viewerId) {
        MessageByIdEntity m = messageRepo.findById(messageId)
                .orElseThrow(() -> new ResourceNotFoundException("Message", "id", messageId));
        if (Boolean.TRUE.equals(m.getDeleted())) throw new ResourceNotFoundException("Message", "id", messageId);
        if (!viewerId.equals(m.getSenderId())) {
            throw new ForbiddenException("Only the sender can see message info.", "ACCESS_FORBIDDEN");
        }
        Conversation c = conversationRepo.findById(m.getConversationId()).filter(x -> x.getDeletedAt() == null)
                .orElseThrow(() -> new ResourceNotFoundException("Conversation", "id", m.getConversationId()));
        List<GroupStore.Cursor> cursors = store.cursors(c.getId()).stream()
                .filter(x -> !x.userId().equals(viewerId)).toList();
        // Symmetric receipt privacy: people who turned read receipts off are neither listed nor counted.
        Set<UUID> sharers = chatSettings.receiptSharersAmong(cursors.stream().map(GroupStore.Cursor::userId).toList());
        List<GroupStore.Cursor> visible = cursors.stream().filter(x -> sharers.contains(x.userId())).toList();
        int seen = ReceiptCursors.seenBy(messageId, visible.stream().map(GroupStore.Cursor::lastRead).toList());
        int delivered = ReceiptCursors.seenBy(messageId, visible.stream().map(GroupStore.Cursor::lastDelivered).toList());
        boolean list = c.isDirect() || cursors.size() + 1 <= props.getSeenListMaxMembers();
        List<SeenPerson> people = List.of();
        if (list) {
            List<UUID> ids = visible.stream().filter(x -> x.lastRead() >= messageId).map(GroupStore.Cursor::userId).toList();
            Map<UUID, User> users = ids.isEmpty() ? Map.of()
                    : userRepository.findActiveByIdIn(ids).stream().collect(Collectors.toMap(User::getId, u -> u));
            people = ids.stream().map(id -> users.get(id)).filter(java.util.Objects::nonNull)
                    .map(u -> new SeenPerson(u.getId(), u.getUsername(), u.getFullName())).toList();
        }
        int fwd = forwardCount(messageId);
        return new Info(messageId, m.getCreatedAt(), m.getEditedAt(), cursors.size(), seen, delivered, list, people,
                fwd, fwd >= props.getForwardedManyThreshold());
    }
}
