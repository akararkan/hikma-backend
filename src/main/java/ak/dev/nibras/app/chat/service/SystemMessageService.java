package ak.dev.nibras.app.chat.service;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByConversationEntity;
import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByConversationRepository;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.enums.MessageType;
import ak.dev.nibras.app.chat.enums.SystemEventType;
import ak.dev.nibras.app.chat.mapper.ChatMapper;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.repository.ConversationMemberRepository;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.util.ChatBuckets;
import ak.dev.nibras.app.chat.util.SnowflakeIdGenerator;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Writes {@link MessageType#SYSTEM} timeline entries for group lifecycle events
 * (member added, title changed, …). They are ordinary rows in the message log so
 * they appear inline, paginate normally, and update the inbox preview — no
 * separate mechanism. Shared by {@code ConversationService} and
 * {@code GroupMemberService}.
 *
 * <p><b>Not moderated, deliberately.</b> This path bypasses
 * {@code MessageService.persist} and every body it writes is platform-composed;
 * the only user-controlled text any of them carries is an embedded group
 * title, and that title is already scored where it is set
 * ({@code ConversationService.update}) under the
 * strict edit policy, which refuses the change unless it clears. Scoring it a
 * second time here would double-charge the same text and open a case pointing at
 * a system row no moderator can act on.</p>
 */
@Service
@RequiredArgsConstructor
public class SystemMessageService {

    /** Numbers each system note (change set 034). */
    private final ak.dev.nibras.app.chat.seq.ChatSeqStore seqStore;

    private final SnowflakeIdGenerator snowflake;
    private final MessageByConversationRepository messageRepo;
    private final MessageByIdRepository messageByIdRepo;
    private final ConversationRepository conversationRepo;
    private final ConversationMemberRepository memberRepo;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatMapper mapper;
    private final UserRepository userRepository;

    /**
     * Append a SYSTEM message and broadcast it to every readable member.
     *
     * @return the Snowflake id of the system message.
     */
    @org.springframework.transaction.annotation.Transactional
    public long write(UUID conversationId, SystemEventType event, UUID actorId, String text) {
        return write(conversationId, event, actorId, text, null, null);
    }

    /**
     * Overload for callers that emit several system messages in one action (e.g.
     * a batch member add): pass the precomputed recipient list and actor map so
     * each write skips its own member-list and user queries.
     */
    @org.springframework.transaction.annotation.Transactional
    public long write(UUID conversationId, SystemEventType event, UUID actorId, String text,
                      List<UUID> knownRecipients, Map<UUID, User> knownUsers) {
        return write(conversationId, event, actorId, text, null, knownRecipients, knownUsers);
    }

    /**
     * Same, plus structured parameters ({@code {"k":"chat.group.member_added","p":{"actor":"…","target":"…","n":3}}})
     * so clients can render the event in the viewer's language with correct plural and name handling. {@code text}
     * stays the English fallback every older client already shows.
     */
    @org.springframework.transaction.annotation.Transactional
    public long write(UUID conversationId, SystemEventType event, UUID actorId, String text, String systemParams,
                      List<UUID> knownRecipients, Map<UUID, User> knownUsers) {
        long id = snowflake.nextId();
        int bucket = ChatBuckets.bucketOf(id);
        Instant now = Instant.now();

        MessageByConversationEntity row = MessageByConversationEntity.builder()
                .conversationId(conversationId).bucket(bucket).messageId(id)
                .senderId(actorId).type(MessageType.SYSTEM.name())
                .body(text).systemEvent(event.name()).systemParams(systemParams)
                .deleted(false).createdAt(now)
                .build();
        messageRepo.save(row);
        messageByIdRepo.save(MessageByIdEntity.builder()
                .messageId(id).conversationId(conversationId).bucket(bucket)
                .senderId(actorId).type(MessageType.SYSTEM.name())
                .body(text).systemEvent(event.name()).systemParams(systemParams)
                .deleted(false).createdAt(now)
                .build());

        // A system note has no sender to name in the list ("You: …" would be wrong for "X joined").
        conversationRepo.advanceLastMessage(conversationId, id,
                LocalDateTime.ofInstant(now, ZoneOffset.UTC), text, null);
        long seq = seqStore.assign(conversationId, id);   // system notes are numbered like any visible message

        List<UUID> recipients = knownRecipients != null
                ? knownRecipients : memberRepo.findReadableMemberIds(conversationId);
        Map<UUID, User> users = knownUsers != null ? knownUsers
                : actorId == null ? Map.of()
                : userRepository.findActiveByIdIn(List.of(actorId)).stream()
                    .collect(java.util.stream.Collectors.toMap(User::getId, u -> u));

        ChatRealtimeEvent evt = ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.MESSAGE_NEW)
                .conversationId(conversationId)
                .message(mapper.toMessage(row, users, List.of(), null).withSeq(seq))
                .build();
        broadcaster.broadcast(recipients, evt);
        return id;
    }
}
