package ak.dev.nibras.app.chat.attachments;

import ak.dev.nibras.app.chat.realtime.ChatRealtimeBroadcaster;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEvent;
import ak.dev.nibras.app.chat.realtime.ChatRealtimeEventType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Pushes an upload's progress through the states to its SENDER only — receivers learn nothing until READY (§2.2). */
@Component
@RequiredArgsConstructor
public class ChatAttachmentEvents {

    private final ChatRealtimeBroadcaster broadcaster;

    public void ready(ChatAttachment a) {
        broadcaster.broadcastTo(a.uploaderId(), ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.ATTACHMENT_READY)
                .conversationId(a.conversationId())
                .attachment(AttachmentView.of(a))
                .build());
    }

    public void updated(ChatAttachment a) {
        broadcaster.broadcastTo(a.uploaderId(), ChatRealtimeEvent.builder()
                .eventType(ChatRealtimeEventType.ATTACHMENT_UPDATED)
                .conversationId(a.conversationId())
                .attachment(AttachmentView.of(a))
                .build());
    }
}
