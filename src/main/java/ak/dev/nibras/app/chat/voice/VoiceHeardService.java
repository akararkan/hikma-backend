package ak.dev.nibras.app.chat.voice;

import ak.dev.nibras.app.chat.attachments.AttachmentKind;
import ak.dev.nibras.app.chat.attachments.AttachmentState;
import ak.dev.nibras.app.chat.attachments.AttachmentView;
import ak.dev.nibras.app.chat.attachments.ChatAttachment;
import ak.dev.nibras.app.chat.attachments.ChatAttachmentStore;
import ak.dev.nibras.app.chat.attachments.ChatFeature;
import ak.dev.nibras.app.chat.attachments.ChatMediaProperties;
import ak.dev.nibras.app.chat.attachments.ChatMembershipGuard;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import ak.dev.nibras.app.chat.service.ChatSettingsService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.UUID;

/**
 * "Heard" for voice messages (spec §3.4): once a listener played a voice message the SENDER is told — but only if
 * the read-receipt settings of BOTH people allow it (symmetric, exactly like read receipts), and only the first time
 * per listener. When the setting forbids it the call still succeeds and nothing at all is sent: the listener's app
 * cannot tell, and the sender learns nothing.
 */
@Service
@RequiredArgsConstructor
public class VoiceHeardService {

    private final ChatAttachmentStore store;
    private final ChatMembershipGuard guard;
    private final ChatSettingsService settings;
    private final StringRedisTemplate redis;
    private final ChatRealtimeBroadcaster broadcaster;
    private final ChatMediaProperties props;

    /** @return true when the sender was notified. */
    public boolean heard(UUID listenerId, UUID attachmentId) {
        ChatFeature.VOICE.require(props);
        if (!props.getVoice().isHeardReceipts()) return false;
        ChatAttachment a = store.find(attachmentId).orElse(null);
        if (a == null || a.kind() != AttachmentKind.VOICE || a.state() != AttachmentState.READY || a.messageId() == null) return false;
        if (a.uploaderId().equals(listenerId) || !guard.canView(a.conversationId(), listenerId)) return false;
        if (!settings.readReceiptsBetween(listenerId, a.uploaderId())) return false;

        String key = "chat:voice:heard:" + attachmentId;
        Long added = redis.opsForSet().add(key, listenerId.toString());
        if (added == null || added == 0) return false;                         // this listener already counted
        redis.expire(key, Duration.ofDays(30));
        broadcaster.broadcastTo(a.uploaderId(), ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.VOICE_HEARD)
                .conversationId(a.conversationId())
                .messageId(a.messageId())
                .userId(listenerId)
                .attachment(AttachmentView.of(a))
                .build());
        return true;
    }
}
