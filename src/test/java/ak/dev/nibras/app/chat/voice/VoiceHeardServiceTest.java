package ak.dev.nibras.app.chat.voice;

import ak.dev.nibras.app.chat.attachments.*;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class VoiceHeardServiceTest {

    ChatAttachmentStore store = mock(ChatAttachmentStore.class);
    ChatMembershipGuard guard = mock(ChatMembershipGuard.class);
    ChatSettingsService settings = mock(ChatSettingsService.class);
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked") SetOperations<String, String> sets = mock(SetOperations.class);
    ChatRealtimeBroadcaster broadcaster = mock(ChatRealtimeBroadcaster.class);
    ChatMediaProperties props = new ChatMediaProperties();
    VoiceHeardService service = new VoiceHeardService(store, guard, settings, redis, broadcaster, props);

    final UUID sender = UUID.randomUUID(), listener = UUID.randomUUID(), conv = UUID.randomUUID(), id = UUID.randomUUID();

    private ChatAttachment voice(AttachmentState state, Long messageId, AttachmentKind kind) {
        return new ChatAttachment(id, sender, conv, messageId, kind, state, "v.m4a", "audio/mp4", 1L, 1, null, "k", null, null, null, 3000, null, false,
                null, null, null, null, null, 0, false, OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now(), null);
    }

    @BeforeEach
    void setUp() {
        when(redis.opsForSet()).thenReturn(sets);
        when(sets.add(anyString(), anyString())).thenReturn(1L);
        when(store.find(id)).thenReturn(Optional.of(voice(AttachmentState.READY, 77L, AttachmentKind.VOICE)));
        when(guard.canView(conv, listener)).thenReturn(true);
        when(settings.readReceiptsBetween(listener, sender)).thenReturn(true);
    }

    @Test void theSenderIsToldOnceWhenBothAllowReceipts() {
        assertThat(service.heard(listener, id)).isTrue();
        ArgumentCaptor<ChatRealtimeEvent> ev = ArgumentCaptor.forClass(ChatRealtimeEvent.class);
        verify(broadcaster).broadcastTo(org.mockito.ArgumentMatchers.eq(sender), ev.capture());
        assertThat(ev.getValue().getEventType()).isEqualTo(ChatRealtimeEventType.VOICE_HEARD);
        assertThat(ev.getValue().getMessageId()).isEqualTo(77L);
        assertThat(ev.getValue().getUserId()).isEqualTo(listener);

        when(sets.add(anyString(), anyString())).thenReturn(0L);                       // the same listener again
        assertThat(service.heard(listener, id)).isFalse();
        verify(broadcaster, times(1)).broadcastTo(any(), any());
    }

    @Test void whenReceiptsAreOffNothingIsSentAndNothingIsRecorded() {
        when(settings.readReceiptsBetween(listener, sender)).thenReturn(false);
        assertThat(service.heard(listener, id)).isFalse();
        verifyNoInteractions(broadcaster);
        verify(sets, never()).add(anyString(), anyString());
    }

    @Test void onlyListenersWhoCanSeeTheMessageCountAndNeverTheSenderThemselves() {
        assertThat(service.heard(sender, id)).isFalse();
        UUID outsider = UUID.randomUUID();
        when(guard.canView(conv, outsider)).thenReturn(false);
        assertThat(service.heard(outsider, id)).isFalse();
        verifyNoInteractions(broadcaster);
    }

    @Test void onlyReadyVoiceMessagesThatWereSentCount() {
        when(store.find(id)).thenReturn(Optional.of(voice(AttachmentState.PROCESSING, 77L, AttachmentKind.VOICE)));
        assertThat(service.heard(listener, id)).isFalse();
        when(store.find(id)).thenReturn(Optional.of(voice(AttachmentState.READY, null, AttachmentKind.VOICE)));
        assertThat(service.heard(listener, id)).isFalse();
        when(store.find(id)).thenReturn(Optional.of(voice(AttachmentState.READY, 77L, AttachmentKind.FILE)));
        assertThat(service.heard(listener, id)).isFalse();
        when(store.find(id)).thenReturn(Optional.empty());
        assertThat(service.heard(listener, id)).isFalse();
        verifyNoInteractions(broadcaster);
    }

    @Test void theConfigSwitchTurnsHeardOff() {
        props.getVoice().setHeardReceipts(false);
        assertThat(service.heard(listener, id)).isFalse();
        verifyNoInteractions(broadcaster);
    }
}
