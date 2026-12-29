package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.cassandra.entity.MessageByIdEntity;
import ak.dev.nibras.app.chat.cassandra.repository.MessageByIdRepository;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.repository.ConversationRepository;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import ak.dev.nibras.app.common.exception.ForbiddenException;
import ak.dev.nibras.app.user.entity.User;
import ak.dev.nibras.app.user.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MessageInfoServiceTest {

    GroupProperties props = new GroupProperties();
    GroupStore store = mock(GroupStore.class);
    MessageByIdRepository messages = mock(MessageByIdRepository.class);
    ConversationRepository conversations = mock(ConversationRepository.class);
    ChatSettingsService settings = mock(ChatSettingsService.class);
    UserRepository users = mock(UserRepository.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") ValueOperations<String, String> ops = mock(ValueOperations.class);
    MessageInfoService svc;

    final UUID cid = UUID.randomUUID(), sender = UUID.randomUUID();
    final long messageId = 5_000;

    @BeforeEach
    void setUp() {
        svc = new MessageInfoService(props, store, messages, conversations, settings, users, redis);
        when(redis.opsForValue()).thenReturn(ops);
        when(messages.findById(messageId)).thenReturn(Optional.of(MessageByIdEntity.builder().messageId(messageId).conversationId(cid)
                .senderId(sender).type("TEXT").body("x").deleted(false).createdAt(Instant.parse("2026-12-19T10:00:00Z")).build()));
    }

    void conversation(ConversationType t) {
        when(conversations.findById(cid)).thenReturn(Optional.of(Conversation.builder().id(cid).type(t).build()));
    }

    /** n members besides the sender; the first {@code readers} have read past the message; the first {@code hidden} turned receipts off. */
    List<UUID> audience(int n, int readers, int hidden) {
        List<UUID> ids = new ArrayList<>(IntStream.range(0, n).mapToObj(i -> UUID.randomUUID()).toList());
        List<GroupStore.Cursor> cursors = new ArrayList<>();
        for (int i = 0; i < n; i++) cursors.add(new GroupStore.Cursor(ids.get(i), i < readers ? messageId + 10 : messageId - 10, messageId + 10));
        cursors.add(new GroupStore.Cursor(sender, messageId, messageId));
        when(store.cursors(cid)).thenReturn(cursors);
        Set<UUID> sharers = new HashSet<>(ids.subList(Math.min(hidden, n), n));
        when(settings.receiptSharersAmong(anyCollection())).thenReturn(sharers);
        when(users.findActiveByIdIn(anyCollection())).thenAnswer(inv -> ((java.util.Collection<UUID>) inv.getArgument(0)).stream()
                .map(id -> User.builder().id(id).username("u" + id.toString().substring(0, 4)).fname("F").lname("L").build()).toList());
        return ids;
    }

    @Test
    void smallGroupsListWhoSawItAndCountDeliveries() {
        conversation(ConversationType.GROUP);
        audience(20, 12, 0);
        var info = svc.info(messageId, sender);
        assertThat(info.listAvailable()).isTrue();
        assertThat(info.seenCount()).isEqualTo(12);
        assertThat(info.seenBy()).hasSize(12);
        assertThat(info.deliveredCount()).isEqualTo(20);
        assertThat(info.audience()).isEqualTo(20);
    }

    @Test
    void groupsAboveFiftyGetCountsNotNames() {
        conversation(ConversationType.GROUP);
        audience(200, 90, 0);
        var info = svc.info(messageId, sender);
        assertThat(info.listAvailable()).isFalse();
        assertThat(info.seenBy()).isEmpty();                 // no list of 90 names in a big group
        assertThat(info.seenCount()).isEqualTo(90);
    }

    @Test
    void theFiftyMemberBoundaryIsInclusive() {
        conversation(ConversationType.GROUP);
        audience(49, 5, 0);                                   // 49 others + the sender = 50 members
        assertThat(svc.info(messageId, sender).listAvailable()).isTrue();
        audience(50, 5, 0);                                   // 51 members
        assertThat(svc.info(messageId, sender).listAvailable()).isFalse();
    }

    @Test
    void peopleWhoTurnedReceiptsOffAreNeitherListedNorCounted() {
        conversation(ConversationType.GROUP);
        audience(10, 10, 4);                                  // all 10 read it, 4 of them share no receipts
        var info = svc.info(messageId, sender);
        assertThat(info.seenCount()).isEqualTo(6);
        assertThat(info.seenBy()).hasSize(6);
    }

    @Test
    void onlyTheSenderMaySeeTheInfo() {
        conversation(ConversationType.GROUP);
        audience(3, 1, 0);
        assertThatThrownBy(() -> svc.info(messageId, UUID.randomUUID())).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void forwardCountsMarkAMessageForwardedManyTimes() {
        conversation(ConversationType.GROUP);
        audience(3, 1, 0);
        when(ops.get("chat:fwd:" + messageId)).thenReturn("4");
        assertThat(svc.info(messageId, sender).forwardedMany()).isFalse();
        when(ops.get("chat:fwd:" + messageId)).thenReturn("5");
        var info = svc.info(messageId, sender);
        assertThat(info.forwardCount()).isEqualTo(5);
        assertThat(info.forwardedMany()).isTrue();             // the threshold is inclusive
    }

    @Test
    void aBrokenCounterStoreNeverBreaksAForwardOrTheInfo() {
        when(redis.opsForValue()).thenThrow(new IllegalStateException("redis down"));
        svc.recordForward(messageId);                          // must not throw
        assertThat(svc.forwardCount(messageId)).isZero();
    }
}
