package ak.dev.nibras.app.chat.group;

import ak.dev.nibras.app.chat.dto.response.MessageResponse;
import ak.dev.nibras.app.chat.entity.Conversation;
import ak.dev.nibras.app.chat.enums.ConversationType;
import ak.dev.nibras.app.chat.group.GroupFanoutService.FanoutJob;
import ak.dev.nibras.app.chat.service.ChatNotificationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Spec §13 "Scale": a group of 1,000 members posting one message — single storage, batched fan-out, cursor receipts —
 * proven here at the fan-out layer: the whole mention set costs ONE SQL statement and the bells leave as batches.
 */
class GroupFanoutServiceTest {

    static final int MEMBERS = 1_000;
    GroupProperties props = new GroupProperties();
    GroupStore store = mock(GroupStore.class);
    ChatNotificationService notifications = mock(ChatNotificationService.class);
    RabbitTemplate rabbit = mock(RabbitTemplate.class);
    ObjectMapper mapper = new ObjectMapper();
    final List<Runnable> deferred = new ArrayList<>();
    GroupFanoutService svc;

    final UUID cid = UUID.randomUUID(), sender = UUID.randomUUID();
    List<UUID> everyone;

    @BeforeEach
    void setUp() {
        props.setFanoutBatchSize(300);
        svc = new GroupFanoutService(props, store, notifications, rabbit, mapper, deferred::add, new SimpleMeterRegistry());
        everyone = new ArrayList<>(IntStream.range(0, MEMBERS).mapToObj(i -> UUID.randomUUID()).toList());
        everyone.add(sender);
    }

    MessageResponse msg(String body, Set<UUID> mentions) {
        return new MessageResponse(77L, cid, sender, "aram", "Aram K", "TEXT", body, List.of(), null, null, null, mentions,
                List.of(), null, false, null, Instant.now(), false, null, null, null);
    }

    Conversation group() { return Conversation.builder().id(cid).type(ConversationType.GROUP).memberCount(MEMBERS + 1).build(); }

    @Test
    void anEveryoneMessageIn1000MembersCostsOneBadgeStatementAndFourQueuedBatches() {
        svc.afterSend(group(), sender, msg("hello @everyone", null), "hello @everyone", false, everyone);

        @SuppressWarnings("unchecked") ArgumentCaptor<java.util.Collection<UUID>> badged = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(store, times(1)).bumpMentions(eq(cid), badged.capture(), eq(77L));           // ONE statement, not 1,000
        assertThat(badged.getValue()).hasSize(MEMBERS).doesNotContain(sender);

        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(rabbit, times(4)).send(eq("irc.topic.exchange"), eq(GroupFanoutService.BELL_KEY), sent.capture());   // 1000 / 300 → 4 batches
        verifyNoInteractions(notifications);                                                   // nothing delivered inside the request
        assertThat(deferred).isEmpty();
    }

    @Test
    void theQueuedBatchesTogetherCoverEveryRecipientExactlyOnce() throws Exception {
        svc.enqueueBells("MENTION", cid, sender, "@aram", "hi", everyone.subList(0, MEMBERS));
        ArgumentCaptor<Message> sent = ArgumentCaptor.forClass(Message.class);
        verify(rabbit, times(4)).send(anyString(), anyString(), sent.capture());
        Set<UUID> seen = new HashSet<>();
        int total = 0;
        for (Message m : sent.getAllValues()) {
            FanoutJob job = mapper.readValue(m.getBody(), FanoutJob.class);
            assertThat(job.recipients().size()).isLessThanOrEqualTo(300);
            assertThat(job.kind()).isEqualTo("MENTION");
            total += job.recipients().size();
            seen.addAll(job.recipients());
        }
        assertThat(total).isEqualTo(MEMBERS);
        assertThat(seen).hasSize(MEMBERS);                                                     // no one twice, no one missing
    }

    @Test
    void whenTheBrokerIsDownTheBatchesAreDeliveredLocallyAndNobodyIsLost() {
        doThrow(new org.springframework.amqp.AmqpConnectException(new java.io.IOException("down")))
                .when(rabbit).send(anyString(), anyString(), any(Message.class));
        svc.enqueueBells("MESSAGE", cid, sender, "@aram", "hi", everyone.subList(0, MEMBERS));
        assertThat(deferred).hasSize(4);                                                       // handed to the executor, not run inline
        deferred.forEach(Runnable::run);
        verify(notifications, times(MEMBERS)).notifyNewMessage(any(), eq(sender), eq(cid), eq("@aram"), eq("hi"));
    }

    @Test
    void aNamedMentionBadgesOnlyThePeopleNamedAndOnlyIfTheyAreMembers() {
        UUID a = everyone.get(0), b = everyone.get(1), outsider = UUID.randomUUID();
        svc.afterSend(group(), sender, msg("hi @a @b @x", Set.of(a, b, outsider, sender)), "hi", false, everyone);
        @SuppressWarnings("unchecked") ArgumentCaptor<java.util.Collection<UUID>> badged = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(store).bumpMentions(eq(cid), badged.capture(), eq(77L));
        assertThat(badged.getValue()).containsExactlyInAnyOrder(a, b);                         // not the outsider, not the author
        verify(rabbit, never()).send(anyString(), anyString(), any(Message.class));            // named mentions ring through the legacy path
    }

    @Test
    void aMessageWithoutMentionsTouchesNothing() {
        svc.afterSend(group(), sender, msg("just talking", null), "just talking", false, everyone);
        verifyNoInteractions(store);
        verifyNoInteractions(rabbit);
        verifyNoInteractions(notifications);
    }

    @Test
    void aSilentEveryoneStillBadgesButNeverRings() {
        svc.afterSend(group(), sender, msg("@everyone shh", null), "shh", true, everyone);
        verify(store).bumpMentions(eq(cid), anyCollection(), eq(77L));
        verifyNoInteractions(rabbit);
        assertThat(deferred).isEmpty();
    }

    @Test
    void theFeatureFlagTurnsTheWholeLayerOff() {
        props.setEnabled(false);
        svc.afterSend(group(), sender, msg("@everyone", null), "x", false, everyone);
        verifyNoInteractions(store);
        verifyNoInteractions(rabbit);
    }

    @Test
    void oneFailingRecipientDoesNotCostTheRestOfTheBatch() {
        UUID bad = everyone.get(2);
        doThrow(new IllegalStateException("push provider down")).when(notifications).notifyMessageMention(eq(bad), any(), any(), any(), any());
        svc.deliver(new FanoutJob("MENTION", cid, sender, "@aram", "hi", everyone.subList(0, 10)));
        verify(notifications, times(10)).notifyMessageMention(any(), any(), any(), any(), any());
    }

    @Test
    void batchHelperSplitsEvenlyAndKeepsTheRemainder() {
        List<Integer> nums = IntStream.range(0, 1_001).boxed().toList();
        List<List<Integer>> parts = GroupFanoutService.batches(nums, 500);
        assertThat(parts).hasSize(3);
        assertThat(parts.get(0)).hasSize(500);
        assertThat(parts.get(2)).hasSize(1);
        assertThat(parts.stream().mapToInt(List::size).sum()).isEqualTo(1_001);
        assertThat(GroupFanoutService.batches(List.of(), 10)).isEmpty();
    }

    @Test
    void messageIsStoredOnceCursorsReplacePerMemberReceipts() {
        // The receipt model is one read cursor per member (ReceiptCursors) — "seen by 12" is arithmetic over 1,000
        // longs, never a 1,000-row write per message. This guards the arithmetic the group info screen relies on.
        long messageId = 5_000;
        List<Long> cursors = new ArrayList<>(IntStream.range(0, MEMBERS).mapToObj(i -> i < 12 ? 6_000L : 4_000L).toList());
        assertThat(ak.dev.nibras.app.chat.settings.ReceiptCursors.seenBy(messageId, cursors)).isEqualTo(12);
        assertThat(ak.dev.nibras.app.chat.settings.ReceiptCursors.deliveredToAll(messageId, cursors)).isFalse();
        assertThat(ak.dev.nibras.app.chat.settings.ReceiptCursors.deliveredToAll(3_999, cursors)).isTrue();
    }
}
